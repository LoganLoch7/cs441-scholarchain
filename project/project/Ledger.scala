package scholarchain.build

import java.nio.charset.StandardCharsets
import java.nio.file.{Files, LinkOption, Path}
import java.security.MessageDigest

/** Reader for the dependency ledger `dependency-ledger/versions.properties`.
  *
  * The ledger is written only by dependency-updater. This file only reads it.
  *
  * This single source file is compiled twice: as part of `project/project` (so that
  * `project/plugins.sbt` can read plugin versions) and, through `project/ledger-shared.sbt`, as
  * part of `project/` (so that `build.sbt` can read library versions). There is one parser and one
  * expected key set.
  *
  * Syntax rules mirror the PreToolUse validator (`LEDGER_PY` in enforce-write-scope.sh): LF only,
  * bytes 0x20-0x7e plus LF, `#` comment lines, empty lines, `key=value` without surrounding
  * whitespace, the key and value regexes below, no SNAPSHOT, no `+`, keys unique
  * case-insensitively, at least one entry. In addition the build requires the exact key set
  * (`ExpectedKeys`): missing and extra keys are errors.
  *
  * No java.util.Properties: it silently accepts duplicates, escapes, continuations and `:`.
  */
object Ledger {
  val RelativePath: String = "dependency-ledger/versions.properties"

  val KeyPattern: String = "^(lib|plugin)\\.[A-Za-z0-9_.-]+/[A-Za-z0-9_.-]+$"
  val ValuePattern: String = "^[0-9]+(\\.[0-9]+)*(-[0-9A-Za-z]+([.-][0-9A-Za-z]+)*)?$"

  // The first 12 keys were requested by build-engineer (Phase 2 rev3 evaluation); Upickle and
  // TypesafeConfig were added in Phase 3, Geny by human ruling (2026-11-08). All were routed through the orchestrator to
  // dependency-updater, the ledger's sole writer. Changing this set is a build-engineer change;
  // the values are dependency-updater's.
  val Scala3Library = "lib.org.scala-lang/scala3-library" // -> scalaVersion
  val ScalaLibrary = "lib.org.scala-lang/scala-library"
  val SparkSql = "lib.org.apache.spark/spark-sql" // %% with CrossVersion.for3Use2_13
  val HadoopClientApi = "lib.org.apache.hadoop/hadoop-client-api"
  val HadoopClientRuntime = "lib.org.apache.hadoop/hadoop-client-runtime"
  val Munit = "lib.org.scalameta/munit"
  val Slf4jApi = "lib.org.slf4j/slf4j-api"
  val LogbackClassic = "lib.ch.qos.logback/logback-classic"
  val ScalafmtCore = "lib.org.scalameta/scalafmt-core" // must equal .scalafmt.conf `version`
  val SbtScalafmt = "plugin.org.scalameta/sbt-scalafmt"
  val SbtAssembly = "plugin.com.eed3si9n/sbt-assembly"
  val SbtNativePackager = "plugin.com.github.sbt/sbt-native-packager"
  // Phase 3 (human ruling): uPickle is the single project-wide JSON library; Typesafe Config backs
  // core's configuration loader. Both are core (Compile) dependencies only.
  val Upickle = "lib.com.lihaoyi/upickle" // %% (upickle_3)
  val TypesafeConfig = "lib.com.typesafe/config"
  // Pins the resolved version of uPickle's transitive geny_3 (a separate release). It is checked by
  // pinsCheck only; the build declares no direct geny dependency.
  val Geny = "lib.com.lihaoyi/geny" // %% (geny_3)

  val ExpectedKeys: Set[String] = Set(
    Scala3Library,
    ScalaLibrary,
    SparkSql,
    HadoopClientApi,
    HadoopClientRuntime,
    Munit,
    Slf4jApi,
    LogbackClassic,
    ScalafmtCore,
    SbtScalafmt,
    SbtAssembly,
    SbtNativePackager,
    Upickle,
    TypesafeConfig,
    Geny
  )

  /** Keys whose values must be equal (one upstream release published as several artifacts). */
  val EqualGroups: Seq[Seq[String]] = Seq(Seq(HadoopClientApi, HadoopClientRuntime))

  final class LedgerException(message: String) extends RuntimeException(message)

  final case class Loaded(path: Path, sha256: String, entries: Map[String, String]) {
    def apply(key: String): String =
      entries.getOrElse(
        key,
        throw new LedgerException(s"ledger key '$key' is not in $RelativePath")
      )
  }

  private val keyRe = java.util.regex.Pattern.compile(KeyPattern)
  private val valueRe = java.util.regex.Pattern.compile(ValuePattern)

  /** Syntax check identical in meaning to LEDGER_PY. Returns entries or the error list. */
  def parse(data: Array[Byte]): Either[Seq[String], Map[String, String]] = {
    val errs = Vector.newBuilder[String]
    if (data.contains('\r'.toByte)) errs += "carriage return (CR) found; use LF line endings only"
    if (
      data.exists { b =>
        val u = b & 0xff
        u > 0x7e || (u < 0x20 && u != 0x0a && u != 0x0d)
      }
    ) errs += "non-ASCII or control byte found"
    val text = new String(data, StandardCharsets.ISO_8859_1)
    val raw = text.split("\n", -1).toVector
    val lines = if (raw.nonEmpty && raw.last.isEmpty) raw.init else raw
    val seen = scala.collection.mutable.LinkedHashMap.empty[String, Int]
    val entries = scala.collection.mutable.LinkedHashMap.empty[String, String]
    var n = 0
    lines.zipWithIndex.foreach { case (line, idx) =>
      val no = idx + 1
      if (line.nonEmpty && !line.startsWith("#")) {
        n += 1
        val stripped = line.dropWhile(isPyStripChar).reverse.dropWhile(isPyStripChar).reverse
        if (line != stripped || !line.contains('='))
          errs += s"line $no: not a key=value line without surrounding whitespace"
        else {
          val eq = line.indexOf('=')
          val key = line.substring(0, eq)
          val value = line.substring(eq + 1)
          if (!keyRe.matcher(key).matches())
            errs += s"line $no: key '$key' does not match $KeyPattern"
          if (
            value.isEmpty || value.toLowerCase(java.util.Locale.ROOT).contains("snapshot") ||
            value.contains('+') || !valueRe.matcher(value).matches()
          )
            errs += s"line $no: value '$value' is not a literal pinned version ($ValuePattern; no SNAPSHOT, no '+')"
          val lower = key.toLowerCase(java.util.Locale.ROOT)
          seen.get(lower) match {
            case Some(first) => errs += s"line $no: duplicate key '$key' (first on line $first)"
            case None        => seen.update(lower, no); entries.update(key, value)
          }
        }
      }
    }
    if (n == 0) errs += "no entries: a blank or comment-only ledger is incomplete"
    val all = errs.result()
    if (all.isEmpty) Right(entries.toMap) else Left(all)
  }

  private def isPyStripChar(c: Char): Boolean =
    c == ' ' || c == '\t' || c == '\r' || c == '\f' || c == '\u000b'

  /** Exact key set and value-equality rules (build-level checks, not hook checks). */
  def checkKeys(entries: Map[String, String]): Seq[String] = {
    val keys = entries.keySet
    val missing = (ExpectedKeys -- keys).toSeq.sorted.map(k => s"missing key: $k")
    val extra = (keys -- ExpectedKeys).toSeq.sorted.map(k => s"unexpected key: $k")
    val unequal = EqualGroups.flatMap { g =>
      val vs = g.flatMap(entries.get).distinct
      if (vs.size > 1)
        Seq(s"keys ${g.mkString(", ")} must have one value, found ${vs.mkString(", ")}")
      else Nil
    }
    missing ++ extra ++ unequal
  }

  def sha256Hex(data: Array[Byte]): String =
    MessageDigest.getInstance("SHA-256").digest(data).map(b => f"${b & 0xff}%02x").mkString

  /** Reads and fully validates the ledger under `buildRoot`. Throws LedgerException listing all
    * errors.
    */
  def load(buildRoot: java.io.File): Loaded = {
    val path = buildRoot.toPath.resolve(RelativePath)
    if (Files.isSymbolicLink(path))
      throw new LedgerException(s"$path is a symbolic link; the ledger must be a regular file")
    if (!Files.isRegularFile(path, LinkOption.NOFOLLOW_LINKS))
      throw new LedgerException(
        s"$path does not exist or is not a regular file; it is created only by dependency-updater"
      )
    val data = Files.readAllBytes(path)
    val entries = parse(data) match {
      case Left(errs) => throw new LedgerException(format(path, errs))
      case Right(e)   => e
    }
    val keyErrs = checkKeys(entries)
    if (keyErrs.nonEmpty) throw new LedgerException(format(path, keyErrs))
    Loaded(path, sha256Hex(data), entries)
  }

  private def format(path: Path, errs: Seq[String]): String =
    (s"invalid dependency ledger $path:" +: errs.map("  - " + _)).mkString("\n")
}
