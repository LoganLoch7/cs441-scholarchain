package scholarchain.hadoop.pipeline

import java.io.File
import java.net.URL
import java.nio.ByteBuffer
import java.nio.charset.{Charset, CodingErrorAction, StandardCharsets}
import java.nio.file.{Files, Path}

import scala.jdk.CollectionConverters.*
import scala.util.Try
import scala.util.control.NonFatal

import com.typesafe.config.{
  Config,
  ConfigException,
  ConfigFactory,
  ConfigIncludeContext,
  ConfigIncluder,
  ConfigIncluderClasspath,
  ConfigIncluderFile,
  ConfigIncluderURL,
  ConfigObject,
  ConfigParseOptions,
  ConfigResolveOptions
}

import scholarchain.core.id.Hashing

/** The inputs of a run, as file paths RELATIVE to the input root given on the command line. */
sealed trait DblpInputs:
  def snapshot: String
  def snapshotYear: Int

final case class SparqlInputs(
    snapshot: String,
    snapshotYear: Int,
    works: Vector[String],
    authorships: Vector[String]
) extends DblpInputs

final case class XmlInputs(
    snapshot: String,
    snapshotYear: Int,
    charset: String,
    files: Vector[String],
    entityTable: Option[(String, String)]
) extends DblpInputs

final case class SourceInputs(files: Vector[String], snapshot: String)

/** A reproducible run configuration (`hadoop-run-config-v1`): ONE HOCON file holding
  *   - `scholarchain { ... }`: the core configuration (core ConfigLoader; hadoop reads `ingestion`
  *     and `blocking` only);
  *   - `scholarchainHadoop { ... }`: hadoop's operational limits ([[PipelineSettings]]);
  *   - `scholarchainHadoopRun { ... }`: the inputs, every path relative to the input root:
  *     {{{
  *     scholarchainHadoopRun {
  *       runConfigVersion = 1
  *       dblp {
  *         route = sparql            # or xml
  *         snapshot = "..."
  *         snapshotYear = 2026
  *         works = ["a.json", ...]   # sparql: one or more files each
  *         authorships = [...]
  *         # xml: files = [...], charset = "ISO-8859-1", entityTable { file = "...", sha256 = "..." }
  *       }
  *       sources {                   # optional; each source optional
  *         openalex { snapshot = "...", files = [...] }
  *         crossref { snapshot = "...", files = [...] }
  *         orcid { snapshot = "...", files = [...] }
  *       }
  *     }
  *     }}}
  * Locations (input root, output root, repository) are NOT in the file: they are given on the
  * command line, so one configuration describes the same logical run on any machine. The SHA-256 of
  * the file's bytes is recorded in the manifest (`run.configSha256`). Unknown keys in the run block
  * are errors (a misspelt key never silently drops an input).
  *
  * The file is read ONCE ([[RunConfigSource]]): the recorded SHA-256, the core configuration and
  * the hadoop blocks all come from those same bytes, and HOCON `include` directives (every form)
  * are refused, so no byte outside the hashed file can change the effective configuration.
  */
final case class RunConfig(
    settings: PipelineSettings,
    dblp: DblpInputs,
    sources: Map[String, SourceInputs],
    sha256: String
):
  /** The pipeline seeds for `inputRoot` (paths resolved below it). */
  def seeds(inputRoot: Path): Either[Vector[String], (DblpSeed, Option[SourceSeed])] =
    val root = inputRoot.toAbsolutePath.normalize
    def res(rel: String): Path = root.resolve(rel).normalize
    val dblpSeed: Either[Vector[String], DblpSeed] = dblp match
      case s: SparqlInputs =>
        Right(
          DblpSparqlSeed(root, s.works.map(res), s.authorships.map(res), s.snapshot, s.snapshotYear)
        )
      case x: XmlInputs =>
        Try(Charset.forName(x.charset)).toEither.left
          .map(_ => Vector(s"dblp.charset '${x.charset}' is not a known charset"))
          .map(cs =>
            DblpXmlSeed(
              root,
              x.files.map(res),
              x.snapshot,
              x.snapshotYear,
              cs,
              x.entityTable.map((f, sha) => res(f) -> sha)
            )
          )
    def role(name: String) = sources.get(name).map(s => SourceRole(s.files.map(res), s.snapshot))
    val src = Option.when(sources.nonEmpty)(
      SourceSeed(root, role("openalex"), role("crossref"), role("orcid"))
    )
    dblpSeed.map(_ -> src)

object RunConfig:
  val Root = "scholarchainHadoopRun"
  val Version = 1
  val SourceNames: Vector[String] = Vector("openalex", "crossref", "orcid")

  /** Reads `file` once and parses exactly the bytes read ([[RunConfigSource.read]]). */
  def load(file: Path): Either[Vector[String], RunConfig] =
    RunConfigSource.read(file).flatMap(fromSource)

  /** Parses a configuration from `bytes` (named `name` in messages); nothing is read from disk. */
  def fromBytes(name: String, bytes: Array[Byte]): Either[Vector[String], RunConfig] =
    RunConfigSource.fromBytes(name, bytes).flatMap(fromSource)

  def fromSource(src: RunConfigSource): Either[Vector[String], RunConfig] =
    for
      settings <- PipelineSettings.fromSource(src)
      run <-
        try
          val c = src.config
          if !c.hasPath(Root) then Left(Vector(s"$Root block is missing"))
          else parseRun(c.getConfig(Root))
        catch case NonFatal(e) => Left(Vector(s"$Root: ${e.getMessage}"))
    yield RunConfig(settings, run._1, run._2, src.sha256)

  private def keys(c: Config): Set[String] = c.root.keySet.asScala.toSet

  private def unknown(where: String, c: Config, allowed: Set[String]): Vector[String] =
    (keys(c) -- allowed).toVector.sorted.map(k => s"$where.$k is not a known key")

  /** A relative, normalised path below the input root (no absolute path, no `..`, no empty). */
  def checkRelative(where: String, p: String): Vector[String] =
    val segs = p.split('/').toVector
    if p.isEmpty then Vector(s"$where: empty path")
    else if p.startsWith("/") || p.contains('\\') || p.contains(':') then
      Vector(s"$where: '$p' must be a relative path with '/' separators")
    else if segs.exists(s => s.isEmpty || s == "." || s == "..") then
      Vector(s"$where: '$p' must not contain empty, '.' or '..' segments")
    else Vector.empty

  private def fileList(
      where: String,
      c: Config,
      key: String
  ): Either[Vector[String], Vector[String]] =
    Try(c.getStringList(key).asScala.toVector).toEither.left
      .map(e => Vector(s"$where.$key: ${e.getMessage}"))
      .flatMap { fs =>
        val errs = Vector.newBuilder[String]
        if fs.isEmpty then errs += s"$where.$key must list at least one file"
        fs.foreach(f => errs ++= checkRelative(s"$where.$key", f))
        fs.groupBy(identity).collect { case (f, xs) if xs.size > 1 => f }.toVector.sorted.foreach {
          f => errs += s"$where.$key lists '$f' more than once"
        }
        val e = errs.result()
        if e.isEmpty then Right(fs) else Left(e)
      }

  private def str(where: String, c: Config, key: String): Either[Vector[String], String] =
    Try(c.getString(key)).toEither.left.map(e => Vector(s"$where.$key: ${e.getMessage}"))

  private def int(where: String, c: Config, key: String): Either[Vector[String], Int] =
    Try(c.getInt(key)).toEither.left.map(e => Vector(s"$where.$key: ${e.getMessage}"))

  private def parseRun(
      r: Config
  ): Either[Vector[String], (DblpInputs, Map[String, SourceInputs])] =
    val top = unknown(Root, r, Set("runConfigVersion", "dblp", "sources"))
    if top.nonEmpty then return Left(top)
    for
      v <- int(Root, r, "runConfigVersion")
      _ <-
        if v == Version then Right(()) else Left(Vector(s"$Root.runConfigVersion must be $Version"))
      d <- Try(r.getConfig("dblp")).toEither.left.map(e => Vector(s"$Root.dblp: ${e.getMessage}"))
      dblp <- parseDblp(d)
      sources <-
        if !r.hasPath("sources") then Right(Map.empty[String, SourceInputs])
        else parseSources(r.getConfig("sources"))
      _ <- noRepeats(dblp, sources)
    yield (dblp, sources)

  private def parseDblp(d: Config): Either[Vector[String], DblpInputs] =
    val w = s"$Root.dblp"
    str(w, d, "route").flatMap {
      case "sparql" =>
        val u = unknown(w, d, Set("route", "snapshot", "snapshotYear", "works", "authorships"))
        if u.nonEmpty then Left(u)
        else
          for
            s <- str(w, d, "snapshot")
            y <- int(w, d, "snapshotYear")
            ws <- fileList(w, d, "works")
            as <- fileList(w, d, "authorships")
          yield SparqlInputs(s, y, ws, as)
      case "xml" =>
        val u =
          unknown(w, d, Set("route", "snapshot", "snapshotYear", "charset", "files", "entityTable"))
        if u.nonEmpty then Left(u)
        else
          for
            s <- str(w, d, "snapshot")
            y <- int(w, d, "snapshotYear")
            cs <- str(w, d, "charset")
            fs <- fileList(w, d, "files")
            et <-
              if !d.hasPath("entityTable") then Right(None)
              else
                val e = d.getConfig("entityTable")
                val ew = s"$w.entityTable"
                val ue = unknown(ew, e, Set("file", "sha256"))
                if ue.nonEmpty then Left(ue)
                else
                  for
                    f <- str(ew, e, "file")
                    _ <- checkRelative(s"$ew.file", f) match
                      case Vector() => Right(())
                      case errs     => Left(errs)
                    sha <- str(ew, e, "sha256")
                    _ <-
                      if CodeProvenance.Hex64.matches(sha) then Right(())
                      else Left(Vector(s"$ew.sha256 must be 64 lowercase hex"))
                  yield Some(f -> sha)
          yield XmlInputs(s, y, cs, fs, et)
      case other => Left(Vector(s"$w.route must be sparql or xml, not '$other'"))
    }

  private def parseSources(s: Config): Either[Vector[String], Map[String, SourceInputs]] =
    val w = s"$Root.sources"
    val u = unknown(w, s, SourceNames.toSet)
    if u.nonEmpty then Left(u)
    else
      SourceNames
        .filter(s.hasPath)
        .foldLeft[Either[Vector[String], Map[String, SourceInputs]]](Right(Map.empty)) {
          (acc, name) =>
            acc.flatMap { m =>
              val c = s.getConfig(name)
              val sw = s"$w.$name"
              val un = unknown(sw, c, Set("snapshot", "files"))
              if un.nonEmpty then Left(un)
              else
                for
                  snap <- str(sw, c, "snapshot")
                  fs <- fileList(sw, c, "files")
                yield m + (name -> SourceInputs(fs, snap))
            }
        }

  /** No file is named by two roles (the pipeline checks again on resolved paths). */
  private def noRepeats(
      d: DblpInputs,
      s: Map[String, SourceInputs]
  ): Either[Vector[String], Unit] =
    val all = (d match
      case x: SparqlInputs => x.works ++ x.authorships
      case x: XmlInputs    => x.files ++ x.entityTable.map(_._1).toVector
    ) ++ s.values.flatMap(_.files)
    val dups = all.groupBy(identity).collect { case (f, xs) if xs.size > 1 => f }.toVector.sorted
    if dups.isEmpty then Right(()) else Left(dups.map(f => s"'$f' is named by more than one role"))

/** The bytes of ONE run-configuration file, read once, and the HOCON parsed from exactly those
  * bytes.
  *
  * @param name
  *   the file name used in messages and as the HOCON origin description
  * @param sha256
  *   SHA-256 of the bytes (recorded as `run.configSha256`)
  * @param text
  *   the bytes decoded as strict UTF-8 (handed unchanged to core's ConfigLoader)
  * @param config
  *   `text` parsed with [[RunConfigSource.RefuseIncludes]] and resolved without system values
  */
final case class RunConfigSource(name: String, sha256: String, text: String, config: Config)

object RunConfigSource:
  val IncludeRefused: String =
    "include directives are not allowed in a run configuration (run.configSha256 covers only " +
      "the bytes of this one file)"

  /** A HOCON includer that refuses every include form: `include "x"`, `file(...)`, `url(...)`,
    * `classpath(...)`, each also inside `required(...)`. It implements the File/URL/Classpath
    * interfaces explicitly: Typesafe Config would otherwise resolve those forms itself without
    * calling a plain [[ConfigIncluder]].
    */
  object RefuseIncludes
      extends ConfigIncluder
      with ConfigIncluderFile
      with ConfigIncluderURL
      with ConfigIncluderClasspath:
    private def refuse(what: String): Nothing =
      throw ConfigException.Generic(s"$IncludeRefused; found: include $what")
    def withFallback(fallback: ConfigIncluder): ConfigIncluder = this
    def include(context: ConfigIncludeContext, what: String): ConfigObject =
      refuse(s"'$what'")
    def includeFile(context: ConfigIncludeContext, what: File): ConfigObject =
      refuse(s"file('$what')")
    def includeURL(context: ConfigIncludeContext, what: URL): ConfigObject =
      refuse(s"url('$what')")
    def includeResources(context: ConfigIncludeContext, what: String): ConfigObject =
      refuse(s"classpath('$what')")

  /** Reads `file` exactly once. */
  def read(file: Path): Either[Vector[String], RunConfigSource] =
    Try(Files.readAllBytes(file)).toEither.left
      .map(e => Vector(s"$file: $e"))
      .flatMap(bytes => fromBytes(file.toString, bytes))

  def fromBytes(name: String, bytes: Array[Byte]): Either[Vector[String], RunConfigSource] =
    val sha = Hashing.sha256Hex(bytes)
    val decoded =
      try
        Right(
          StandardCharsets.UTF_8
            .newDecoder()
            .onMalformedInput(CodingErrorAction.REPORT)
            .onUnmappableCharacter(CodingErrorAction.REPORT)
            .decode(ByteBuffer.wrap(bytes))
            .toString
        )
      catch case NonFatal(e) => Left(Vector(s"$name: not valid UTF-8 ($e)"))
    decoded.flatMap { text =>
      try
        val options =
          ConfigParseOptions.defaults().setOriginDescription(name).setIncluder(RefuseIncludes)
        val c = ConfigFactory.parseString(text, options).resolve(ConfigResolveOptions.noSystem())
        Right(RunConfigSource(name, sha, text, c))
      catch case NonFatal(e) => Left(Vector(s"$name: ${e.getMessage}"))
    }
