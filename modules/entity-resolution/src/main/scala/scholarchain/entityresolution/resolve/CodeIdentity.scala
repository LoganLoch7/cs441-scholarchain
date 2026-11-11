package scholarchain.entityresolution.resolve

import java.net.{URI, URL, URLClassLoader}
import java.nio.file.{Files, LinkOption, Path, Paths}
import java.util.jar.{Attributes, JarFile}

import scala.collection.mutable
import scala.jdk.CollectionConverters.*
import scala.util.Using
import scala.util.control.NonFatal

import scholarchain.core.id.{CodePointOrder, Hashing}
import scholarchain.core.json.ScholarJson

/** The identity of the code that produced an ER run, a calibration report or a freeze record
  * (SPEC.md sections 19.3, 24.1, 25.4, 26.4, 27.3 and 27.9; method `er-code-digest-v6` since
  * ER-9c).
  *
  *   - `codeRevision`: the git commit given by the caller (`--code-revision`, also the run
  *     manifest's `codeRevision`). RECORDED, never relied on: the binding holds without it;
  *   - `treeState`: `clean`, `dirty` or `unknown`, ATTESTED by the caller (the tool runs no git
  *     command). RECORDED; held-out evaluation additionally requires `clean`, but the binding below
  *     does not depend on it;
  *   - `moduleCodeDigest`: computed by the tool from EVERY classpath root of the running class
  *     loader chain that holds a file under `scholarchain/entityresolution/` (ER-8, H8-A1; the root
  *     of the running class [[CodeIdentity]] must be one of them): with one such root, the digest
  *     of that root (the v2/v3 per-root formula); with several (for example the module's test
  *     classes, or additional module code in a second classes directory or jar), their per-root
  *     digests combined, so additional module code in another root changes the digest;
  *   - `coreCodeDigest`: computed the same way from EVERY classpath root of the chain that holds a
  *     file under `scholarchain/core/`; every core anchor class ([[CoreAnchors]]) must be loaded
  *     from one of them and be one of the hashed files. Every core package is covered;
  *   - `libraryDigest` (since er-code-digest-v5, ER-9 H9-A1; `rest:` keys since v6, ER-9c):
  *     computed by the tool over EVERY other classpath root of the enumerated chain (every root
  *     that is not a module or core tree root: all runtime dependency jars and directories actually
  *     on the classpath), each by a location-independent key ([[libraryRootKey]]); the
  *     [[LibraryAnchors]] are only a sanity check (they must come from a hashed root). The JDK
  *     (platform and bootstrap classes of the runtime image) is not hashed; its vendor and version
  *     are recorded for information;
  *   - `configResourceDigest` (ER-7, H7-A1): computed by the tool from the BYTES of every
  *     configuration resource ([[ConfigResourceNames]], for example core's `reference.conf`, which
  *     lies outside `scholarchain/core/`) visible to the class loader core's `ConfigLoader` uses,
  *     in that loader's order (the order Typesafe Config merges them);
  *   - `method`: [[Method]].
  *
  * The running identity is computed only when the class loader chain is exactly the verified forked
  * runtime chain [[CodeIdentity.SupportedChain]] (ER-8c F2; other enumerable arrangements are
  * analysis-only, [[CodeIdentity.analysisIdentity]]), directory roots contain no symbolic link at
  * or under the hashed prefixes (ER-8c F1, [[CodeIdentity.directoryLinkFinding]]), and the chain
  * can be ENUMERATED ([[loaderChain]]: only known loader types, `file:` classpath roots, no nested
  * jars, no multi-release `scholarchain/` entries, no named module defining `scholarchain`
  * packages, and the resources the chain serves agree with the enumerated roots, including
  * `java.class.path` for the JDK application loader, [[agreementFindings]]) and no class is
  * shadowed (every hashed module and core class file resolves, through the class loader of its
  * code, to exactly ONE classpath location, inside the root that holds it, [[shadowingFindings]]).
  * Otherwise there is no running identity, and every verification (runs, calibration, freeze,
  * held-out) fails closed.
  *
  * Fields added after ER-2 have defaults only so that older records still parse; an empty digest
  * never equals the running code, so such a record fails closed.
  */
final case class CodeIdentity(
    codeRevision: String,
    treeState: String,
    moduleCodeDigest: String,
    method: String,
    coreCodeDigest: String = "",
    libraryDigest: String = "",
    configResourceDigest: String = "",
    /** ER-9c (er-code-digest-v6): digest of the JVM input arguments; RECORDED, never compared. */
    jvmArgumentsDigest: String = ""
):
  /** This identity without its informational fields (the JVM-arguments digest): what every
    * comparison between two recorded identities uses (ER-9c).
    */
  def comparable: CodeIdentity = copy(jvmArgumentsDigest = "")

/** One class loader of the running loader chain and the classpath roots it reads (ER-8, H8-A1).
  * `loaderClass` is the loader's runtime class name (`bootstrap` for the JDK boot loader).
  */
final case class LoaderLayer(loaderClass: String, roots: Vector[Path])

object CodeIdentity:
  given ScholarJson.ReadWriter[CodeIdentity] = ScholarJson.macroRW

  val MethodId: String = "er-code-digest-v6"

  /** Method IDs of earlier records: never the running code. */
  val RetiredMethodIds: Set[String] = Set(
    "er-code-digest-v1",
    "er-code-digest-v2",
    "er-code-digest-v3",
    "er-code-digest-v4",
    "er-code-digest-v5"
  )

  val Method: String =
    s"$MethodId: module = sha256 over sorted '<path> <sha256>' lines of every file under " +
      "scholarchain/entityresolution/ in EVERY classpath root of the running class loader chain " +
      "that holds such a file (one root: that root's digest; several: their digests combined); " +
      "core = the same over every file under scholarchain/core/ of every classpath root of the " +
      "chain that holds such a file (validation, blocking, id, model, json, config, enums, " +
      "provenance, schema, time; every core anchor class must be among them); libraries = sha256 " +
      "over the sorted keys of EVERY other classpath root of the chain (every non-module, " +
      "non-core root: a jar keyed 'jar:<sha256 of its bytes>', a directory 'dir:<digest of its " +
      "sorted <path> <sha256> lines>'), plus 'rest:<digest>' of every module or core root's " +
      "files outside the module and core prefixes (their classes shadow-checked), location " +
      "independent; the JDK (platform and bootstrap classes) is not hashed; JVM options that " +
      "change code outside the classpath (agents, module patching or paths, boot class path, " +
      "system class loader) are refused and the JVM input arguments are recorded as a digest; " +
      "config resources = sha256 over the ordered '<name> <index> " +
      "<sha256>' lines of every reference.conf, application.conf, application.json and " +
      "application.properties resource visible to core's ConfigLoader class loader; the chain " +
      "must be enumerable (known loader types, file: roots, no nested jars, no multi-release " +
      "scholarchain entries, no named scholarchain module, served resources agree with the " +
      "enumerated roots and java.class.path); no class shadowing: every hashed module and core " +
      "class file resolves, through its class loader, to exactly one classpath location inside " +
      "the root that holds it"

  /** Configuration resource names whose bytes are bound (`reference.conf` is what core's
    * `ConfigLoader` merges; the `application.*` names are bound as well, conservatively, because a
    * default Typesafe Config load would read them).
    */
  val ConfigResourceNames: Vector[String] = Vector(
    "reference.conf",
    "application.conf",
    "application.json",
    "application.properties"
  )

  val TreeStates: Set[String] = Set("clean", "dirty", "unknown")

  val ModulePrefix = "scholarchain/entityresolution/"
  val CorePrefix = "scholarchain/core/"

  /** One loaded class per core package. Decisions depend on normalisation and identifier rules
    * (validation), features, similarity, name folding, blocking, signatures and membership
    * (blocking), identifiers (id), records (model), codecs (json), configuration loading and the
    * threshold ordering (config), enums, provenance, schema versions and time windows; all are
    * covered.
    */
  val CoreAnchors: Vector[String] = Vector(
    "scholarchain.core.validation.Normalize$",
    "scholarchain.core.validation.IdentifierRules$",
    "scholarchain.core.blocking.CandidateFeatures$",
    "scholarchain.core.blocking.Similarity$",
    "scholarchain.core.blocking.NameFold$",
    "scholarchain.core.blocking.Blocking$",
    "scholarchain.core.blocking.CandidateBlockMembers$",
    "scholarchain.core.blocking.ResearcherSignature$",
    "scholarchain.core.blocking.WorkSignature$",
    "scholarchain.core.id.Hashing$",
    "scholarchain.core.id.SourceRefs$",
    "scholarchain.core.model.MatchDecision$",
    "scholarchain.core.model.ExactIdentifierGroup$",
    "scholarchain.core.json.ScholarJson$",
    "scholarchain.core.json.Wire$",
    "scholarchain.core.config.ConfigLoader$",
    "scholarchain.core.enums.MatchOutcome",
    "scholarchain.core.provenance.Provenance$",
    "scholarchain.core.schema.SchemaVersion$package$SchemaVersion$",
    "scholarchain.core.time.TimeWindow$"
  )

  /** One loaded class per third-party runtime library the decisions depend on. */
  val LibraryAnchors: Vector[String] = Vector(
    "upickle.default$",
    "ujson.Value",
    "com.typesafe.config.ConfigFactory",
    "scala.collection.immutable.Vector",
    "scala.runtime.Scala3RunTime$"
  )

  // ------------------------------------------------------------------ class loader chain (v4)

  /** The JDK application class loader: its classpath roots are `java.class.path`. */
  val AppLoaderClass = "jdk.internal.loader.ClassLoaders$AppClassLoader"

  /** The JDK platform class loader: JDK modules only (no classpath roots; the JDK is not hashed).
    */
  val PlatformLoaderClass = "jdk.internal.loader.ClassLoaders$PlatformClassLoader"

  /** Loader types whose classpath roots are exactly their `URLClassLoader.getURLs`: ONLY the JDK's
    * own `java.net.URLClassLoader` (exact class; a subclass could serve classes from elsewhere and
    * is refused). The supported runtime is the forked JDK chain (AppClassLoader >
    * PlatformClassLoader > bootstrap, SPEC.md section 26.4); a plain URLClassLoader over file roots
    * is equally enumerable (tests build one). Every other loader type, including sbt's in-process
    * loaders (`sbt.*`, `xsbt.*`), is refused: in-process execution has no running identity.
    */
  val UrlLoaderTypes: Set[String] = Set("java.net.URLClassLoader")

  private def normal(p: Path): Path = p.toAbsolutePath.normalize

  private def fileRoot(u: URL, at: String): Either[String, Path] =
    if u.getProtocol != "file" then
      Left(s"$at: classpath URL $u is not a file: URL (non-file or nested roots are refused)")
    else
      try Right(normal(Paths.get(u.toURI)))
      catch
        case NonFatal(e) => Left(s"$at: classpath URL $u unusable (${e.getClass.getSimpleName})")

  /** `root` and, for a jar, every jar its manifest `Class-Path` names (recursively; a URL class
    * loader reads them too). Missing entries provide no class and are skipped.
    */
  private def expand(
      root: Path,
      at: String,
      seen: mutable.LinkedHashSet[Path]
  ): Either[String, Unit] =
    if seen.contains(root) then Right(())
    else
      seen += root
      if !Files.isRegularFile(root) then Right(())
      else
        try
          val cp = Using.resource(JarFile(root.toFile)) { j =>
            Option(j.getManifest)
              .flatMap(m => Option(m.getMainAttributes.getValue(Attributes.Name.CLASS_PATH)))
              .toVector
              .flatMap(_.trim.split("\\s+").toVector.filter(_.nonEmpty))
          }
          val base = Option(root.getParent).getOrElse(root).toUri
          cp.foldLeft[Either[String, Unit]](Right(())) { (acc, entry) =>
            acc.flatMap { _ =>
              val u = base.resolve(URI(null, null, entry, null))
              if u.getScheme != "file" then
                Left(s"$at: manifest Class-Path entry '$entry' of $root is not a file: URL")
              else expand(normal(Paths.get(u)), at, seen)
            }
          }
        catch
          case NonFatal(e) =>
            Left(s"$at: classpath jar $root cannot be read (${e.getClass.getSimpleName})")

  private def chainNames(start: ClassLoader): String =
    Iterator
      .iterate(start)(_.getParent)
      .takeWhile(_ != null)
      .map(_.getClass.getName)
      .mkString(" > ") + " > bootstrap"

  /** The loader chain of `start` (itself, its parents, the bootstrap loader) with the classpath
    * roots each reads, or why it cannot be enumerated: an unknown loader type, a non-`file:` URL
    * (including nested jars), a missing or malformed `java.class.path` for the JDK application
    * loader, an unreadable jar, or a named module that defines `scholarchain` packages (module
    * layers are not enumerated).
    */
  def loaderChain(start: ClassLoader): Either[String, Vector[LoaderLayer]] =
    try
      val named = ModuleLayer
        .boot()
        .modules()
        .asScala
        .toVector
        .filter(
          _.getPackages.asScala.exists(p => p == "scholarchain" || p.startsWith("scholarchain."))
        )
        .map(_.getName)
        .sorted
      if named.nonEmpty then
        Left(s"named module(s) ${named.mkString(", ")} define scholarchain packages")
      else
        val layers = Vector.newBuilder[LoaderLayer]
        var l = start
        var err: Option[String] = None
        while l != null && err.isEmpty do
          val name = l.getClass.getName
          val roots: Either[String, Vector[Path]] =
            if name == PlatformLoaderClass then Right(Vector.empty)
            else if name == AppLoaderClass then
              Option(System.getProperty("java.class.path")) match
                case None | Some("") =>
                  Left("the JDK application loader is in the chain but java.class.path is missing")
                case Some(cp) =>
                  val entries = cp.split(java.io.File.pathSeparator, -1).toVector
                  if entries.exists(_.isEmpty) then
                    Left("java.class.path has an empty entry (the working directory)")
                  else Right(entries.map(e => normal(Paths.get(e))))
            else if UrlLoaderTypes(name) && l.isInstanceOf[URLClassLoader] then
              l.asInstanceOf[URLClassLoader]
                .getURLs
                .toVector
                .foldLeft[Either[String, Vector[Path]]](Right(Vector.empty))((acc, u) =>
                  acc.flatMap(v => fileRoot(u, name).map(v :+ _))
                )
            else
              Left(
                s"unknown class loader type $name in the loader chain [${chainNames(start)}]; " +
                  "its classpath roots cannot be enumerated"
              )
          roots match
            case Left(e)   => err = Some(e)
            case Right(rs) =>
              val seen = mutable.LinkedHashSet.empty[Path]
              rs.foldLeft[Either[String, Unit]](Right(()))((acc, r) =>
                acc.flatMap(_ => expand(r, name, seen))
              ) match
                case Left(e)  => err = Some(e)
                case Right(_) => layers += LoaderLayer(name, seen.toVector)
          l = l.getParent
        err match
          case Some(e) => Left(e)
          case None    =>
            val boot = Option(System.getProperty("jdk.boot.class.path.append"))
              .filter(_.nonEmpty)
              .toVector
              .flatMap(_.split(java.io.File.pathSeparator).toVector.filter(_.nonEmpty))
              .map(e => normal(Paths.get(e)))
            Right(layers.result() :+ LoaderLayer("bootstrap", boot))
    catch case NonFatal(e) => Left(s"loader chain: ${e.getClass.getSimpleName}")

  /** ER-8c (F1): why a directory root cannot be hashed faithfully at `prefix`, if it cannot. A
    * class loader serves classes through symbolic links, while the digest walk does not follow
    * them, so a link would be served but not hashed. Refused: the root itself being a symbolic
    * link, a symbolic link at any directory on the path from the root to the prefix (for example
    * `scholarchain/` or `scholarchain/core/` itself), and any symbolic link or any entry that is
    * neither a regular file nor a directory at or under the prefix (the whole root for an empty
    * prefix). Nothing is followed.
    */
  def directoryLinkFinding(root: Path, prefix: String): Option[String] =
    val nf = LinkOption.NOFOLLOW_LINKS
    if Files.isSymbolicLink(root) then Some(s"classpath root $root is a symbolic link (refused)")
    else
      val segs = prefix.split('/').toVector.filter(_.nonEmpty)
      val comps = segs.indices.toVector.map(i => root.resolve(segs.take(i + 1).mkString("/")))
      comps
        .find(Files.isSymbolicLink(_))
        .map(p => s"$p is a symbolic link (refused: classes served through it are not hashed)")
        .orElse {
          val base = comps.lastOption.getOrElse(root)
          if !Files.exists(base, nf) then None
          else if !Files.isDirectory(base, nf) then
            Some(s"$base is neither a directory nor absent (refused)")
          else
            Using.resource(Files.walk(base)) { s =>
              s.iterator().asScala.collectFirst {
                case p if Files.isSymbolicLink(p) =>
                  s"$p is a symbolic link (refused: classes served through it are not hashed)"
                case p if !Files.isRegularFile(p, nf) && !Files.isDirectory(p, nf) =>
                  s"$p is neither a regular file nor a directory (refused)"
              }
            }
        }

  /** Whether the classpath root holds at least one file under `prefix`; a jar with a multi-release
    * entry under `META-INF/versions/<n>/scholarchain/` is refused (the versioned class would be
    * loaded instead of the hashed one); a directory root with a symbolic link at or under the
    * prefix is refused ([[directoryLinkFinding]], ER-8c).
    */
  private def holds(root: Path, prefix: String): Either[String, Boolean] =
    try
      if Files.isDirectory(root) then
        directoryLinkFinding(root, prefix) match
          case Some(e) => Left(e)
          case None    =>
            val base = root.resolve(prefix)
            if !Files.isDirectory(base) then Right(false)
            else
              Using.resource(Files.walk(base))(s => Right(s.anyMatch(p => Files.isRegularFile(p))))
      else if Files.isRegularFile(root) then
        Using.resource(JarFile(root.toFile)) { j =>
          val names = j.stream().iterator().asScala.filter(!_.isDirectory).map(_.getName)
          var found = false
          var versioned = false
          names.foreach { n =>
            if n.startsWith(prefix) then found = true
            if n.startsWith("META-INF/versions/") && n.contains("/scholarchain/") then
              versioned = true
          }
          if versioned then Left(s"classpath jar $root has multi-release scholarchain entries")
          else Right(found)
        }
      else Right(false)
    catch
      case NonFatal(e) => Left(s"classpath root $root cannot be read (${e.getClass.getSimpleName})")

  /** Every distinct classpath root of `layers` that holds a file under `prefix`, in chain order. */
  def treeRoots(layers: Vector[LoaderLayer], prefix: String): Either[String, Vector[Path]] =
    layers
      .flatMap(_.roots)
      .distinct
      .foldLeft[Either[String, Vector[Path]]](Right(Vector.empty))((acc, r) =>
        acc.flatMap(v => holds(r, prefix).map(h => if h then v :+ r else v))
      )

  /** The resource names whose every served location must lie in an enumerated root. */
  val AgreementProbes: Vector[String] =
    Vector("scholarchain/", CorePrefix, ModulePrefix, "META-INF/MANIFEST.MF")

  /** Agreement of the enumerated roots with what the loader actually serves (ER-8, H8-A1; this is
    * also the `java.class.path` agreement for the JDK application loader): every location
    * `loader.getResources` returns for the [[AgreementProbes]] must be a `file:` path inside an
    * enumerated directory root, or a `jar:file:` entry (not nested) of an enumerated jar root;
    * `jrt:` (JDK modules) is accepted only for the manifest probe. Empty means agreement.
    */
  def agreementFindings(loader: ClassLoader, layers: Vector[LoaderLayer]): Vector[String] =
    val roots = layers.flatMap(_.roots).distinct
    val dirs = roots.filter(Files.isDirectory(_))
    val jars = roots.filter(Files.isRegularFile(_)).toSet
    AgreementProbes.flatMap { probe =>
      val urls =
        try Right(loader.getResources(probe).asScala.toVector)
        catch case NonFatal(e) => Left(e.getClass.getSimpleName)
      urls match
        case Left(e)   => Vector(s"$probe: class loader lookup failed ($e)")
        case Right(us) =>
          us.flatMap { u =>
            val ok =
              try
                u.getProtocol match
                  case "file" =>
                    val p = normal(Paths.get(u.toURI))
                    dirs.exists(d => p.startsWith(d))
                  case "jar" =>
                    val s = u.toString.stripPrefix("jar:")
                    val i = s.indexOf("!/")
                    i > 0 && s.indexOf("!/", i + 2) < 0 && s.startsWith("file:") &&
                    jars.contains(normal(Paths.get(URI(s.substring(0, i)))))
                  case "jrt" => probe == "META-INF/MANIFEST.MF"
                  case _     => false
              catch case NonFatal(_) => false
            Option
              .when(!ok)(
                s"$probe is served from $u, which is not inside an enumerated classpath root " +
                  "(the class loader chain does not agree with its enumerated roots / " +
                  "java.class.path)"
              )
              .toVector
          }
    }

  // ------------------------------------------------------------------ digests

  private def digestOf(tag: String, files: Vector[(String, Array[Byte])]): String =
    val lines = files
      .map((n, b) => s"$n ${Hashing.sha256Hex(b)}")
      .sorted(using CodePointOrder.ordering)
    Hashing.digest(tag, lines*)

  /** Every file under `prefix` of a code source (directory or jar), as (relative path, bytes). An
    * empty prefix means every file. A directory root with a symbolic link (or an entry that is
    * neither a regular file nor a directory) at or under the prefix is refused (ER-8c, F1).
    */
  def filesAt(root: Path, prefix: String): Either[String, Vector[(String, Array[Byte])]] =
    try
      if Files.isDirectory(root) then
        val base = if prefix.isEmpty then root else root.resolve(prefix)
        val link = directoryLinkFinding(root, prefix)
        if link.nonEmpty then Left(link.get)
        else if !Files.isDirectory(base) then Left(s"$root has no $prefix")
        else
          Using.resource(Files.walk(base)) { s =>
            val files = s
              .iterator()
              .asScala
              .filter(Files.isRegularFile(_))
              .toVector
              .map(p => root.relativize(p).toString.replace('\\', '/') -> Files.readAllBytes(p))
            Either.cond(files.nonEmpty, files, s"$root: no files under '$prefix'")
          }
      else
        Using.resource(JarFile(root.toFile)) { jar =>
          val files = jar
            .entries()
            .asScala
            .filter(e => !e.isDirectory && e.getName.startsWith(prefix))
            .toVector
            .map(e => e.getName -> Using.resource(jar.getInputStream(e))(_.readAllBytes()))
          Either.cond(files.nonEmpty, files, s"$root: no files under '$prefix'")
        }
    catch case NonFatal(e) => Left(s"code digest of $root: ${e.getClass.getSimpleName}")

  /** The module digest of the code under `root` (a classes directory or a jar). */
  def digestAt(root: Path): Either[String, String] =
    filesAt(root, ModulePrefix).map(digestOf("er-code-digest-v2/module", _))

  /** The core digest of the code under `root` (a classes directory or a jar). */
  def coreDigestAt(root: Path): Either[String, String] =
    filesAt(root, CorePrefix).map(digestOf("er-code-digest-v2/core", _))

  private def codeSourceOf(cls: Class[?]): Either[String, Path] =
    try
      Option(cls.getProtectionDomain.getCodeSource)
        .flatMap(cs => Option(cs.getLocation))
        .map(u => normal(Paths.get(u.toURI)))
        .toRight(s"code source of ${cls.getName} unknown")
    catch case NonFatal(e) => Left(s"code source of ${cls.getName}: ${e.getClass.getSimpleName}")

  private def load(name: String): Either[String, Class[?]] =
    try Right(Class.forName(name, false, classOf[CodeIdentity].getClassLoader))
    catch case NonFatal(e) => Left(s"anchor class $name not loadable (${e.getClass.getSimpleName})")

  private def sequence[A](xs: Vector[Either[String, A]]): Either[String, Vector[A]] =
    xs.foldLeft[Either[String, Vector[A]]](Right(Vector.empty))((acc, x) =>
      acc.flatMap(v => x.map(v :+ _))
    )

  /** Whether `u` (a `file:` or `jar:file:...!/entry` resource URL) lies inside the code source
    * `root` (a classes directory or a jar).
    */
  private def inside(u: java.net.URL, root: Path): Boolean =
    try
      u.getProtocol match
        case "file" =>
          normal(Paths.get(u.toURI)).startsWith(normal(root))
        case "jar" =>
          val s = u.toString.stripPrefix("jar:")
          val i = s.indexOf("!/")
          i > 0 && normal(Paths.get(java.net.URI(s.substring(0, i)))) == normal(root)
        case _ => false
    catch case NonFatal(_) => false

  /** Class-shadowing check (ER-7, H7-A1): every `.class` file among `names` (paths relative to the
    * hashed code source `root`) must resolve, through `loader`, to exactly ONE classpath location,
    * and that location must be inside `root`. A second location (the same class name available from
    * another classpath entry, whichever comes first) or a location outside the hashed tree is a
    * finding: the digest would then not describe the class that can be loaded. Empty means none.
    */
  def shadowingFindings(loader: ClassLoader, root: Path, names: Vector[String]): Vector[String] =
    names
      .filter(_.endsWith(".class"))
      .sorted(using CodePointOrder.ordering)
      .flatMap { n =>
        val urls =
          try Right(loader.getResources(n).asScala.toVector)
          catch case NonFatal(e) => Left(e.getClass.getSimpleName)
        urls match
          case Left(e)          => Vector(s"$n: class loader lookup failed ($e)")
          case Right(Vector())  => Vector(s"$n is not visible to its class loader")
          case Right(Vector(u)) =>
            Option.when(!inside(u, root))(s"$n resolves to $u, outside the hashed $root").toVector
          case Right(us) =>
            Vector(
              s"$n is available from ${us.size} classpath locations (class shadowing): " +
                us.map(_.toString).mkString(", ")
            )
      }

  private def noShadowing(loader: ClassLoader, root: Path, names: Vector[String]) =
    shadowingFindings(loader, root, names) match
      case Vector() => Right(())
      case errs     =>
        Left(
          s"class shadowing or a class outside the hashed code ($root): ${errs.size} finding(s), " +
            errs.take(3).mkString("; ")
        )

  /** The digest of the bytes of every configuration resource ([[ConfigResourceNames]]) visible to
    * `loader`, in the loader's order (ER-7, H7-A1). A changed, added or removed `reference.conf`
    * (wherever it lies on the classpath) changes it.
    */
  def configResourcesDigestOf(loader: ClassLoader): Either[String, String] =
    try
      val lines = ConfigResourceNames.flatMap { n =>
        loader.getResources(n).asScala.toVector.zipWithIndex.map { (u, i) =>
          val bytes = Using.resource(u.openStream())(_.readAllBytes())
          s"$n $i ${Hashing.sha256Hex(bytes)}"
        }
      }
      Right(Hashing.digest("er-code-digest-v3/config-resources", lines*))
    catch case NonFatal(e) => Left(s"config resource digest: ${e.getClass.getSimpleName}")

  /** The per-root digests of every tree root (each `rootTag` digest of one root, after the
    * shadowing check of its class files through `loader`), sorted.
    */
  private def treeDigests(
      loader: ClassLoader,
      roots: Vector[Path],
      prefix: String,
      rootTag: String
  ): Either[String, Vector[String]] =
    sequence(roots.map { root =>
      filesAt(root, prefix).flatMap(files =>
        noShadowing(loader, root, files.map(_._1)).map(_ => digestOf(rootTag, files))
      )
    }).map(_.sorted(using CodePointOrder.ordering))

  private def isInChain(l: ClassLoader, start: ClassLoader): Boolean =
    Iterator.iterate(start)(_.getParent).takeWhile(_ != null).exists(_ eq l)

  /** The module and core digests of the code loaded by `moduleLoader` (whose chain is `layers`),
    * with the module's own code source `moduleRoot`.
    */
  private def moduleAndCore(
      moduleLoader: ClassLoader,
      moduleRoot: Path,
      layers: Vector[LoaderLayer]
  ): Either[String, (String, String)] =
    for
      modRoots <- treeRoots(layers, ModulePrefix)
      _ <- Either.cond(
        modRoots.contains(moduleRoot),
        (),
        s"the module code source $moduleRoot is not an enumerated classpath root"
      )
      modParts <- treeDigests(moduleLoader, modRoots, ModulePrefix, "er-code-digest-v2/module")
      m =
        if modParts.size == 1 then modParts.head
        else Hashing.digest("er-code-digest-v4/module-roots", modParts*)
      classes <- sequence(CoreAnchors.map(load))
      _ <- classes.find(c => !isInChain(c.getClassLoader, moduleLoader)) match
        case Some(c) => Left(s"${c.getName} is loaded outside the module's class loader chain")
        case None    => Right(())
      anchorRoots <- sequence(classes.map(c => codeSourceOf(c).map(c -> _)))
      coreRoots <- treeRoots(layers, CorePrefix)
      _ <- anchorRoots.find((_, r) => !coreRoots.contains(r)) match
        case Some((c, r)) => Left(s"${c.getName} comes from $r, not an enumerated core root")
        case None         => Right(())
      // ER-8c (F1): membership in the HASHED file list of the root (never a path lookup, which
      // would follow a symbolic link)
      hashed <- sequence(
        anchorRoots.map(_._2).distinct.map(r => filesAt(r, CorePrefix).map(fs => r -> fs.map(_._1)))
      ).map(_.toMap)
      _ <- anchorRoots.find { (c, r) =>
        !hashed.getOrElse(r, Vector.empty).contains(c.getName.replace('.', '/') + ".class")
      } match
        case Some((c, r)) => Left(s"${c.getName} is not a hashed file of its code source $r")
        case None         => Right(())
      coreParts <- treeDigests(
        classes.head.getClassLoader,
        coreRoots,
        CorePrefix,
        "er-code-digest-v2/core"
      )
    yield (m, Hashing.digest("er-code-digest-v2/core-roots", coreParts*))

  /** The location-independent key of one library root (er-code-digest-v5, ER-9):
    *   - a jar (regular file): `jar:<sha256 of the jar file's bytes>`; any changed byte changes it,
    *     and a byte-identical copy elsewhere (sbt's background classpath copy for `runMain`, the
    *     coursier cache path for tests) has the same key;
    *   - a directory: `dir:<digest over the sorted '<relative path> <sha256>' lines of every file>`
    *     (symbolic links refused, [[directoryLinkFinding]]); a directory without any file serves
    *     nothing and has no key (None).
    */
  def libraryRootKey(root: Path): Either[String, Option[String]] =
    try
      if Files.isRegularFile(root) && !Files.isSymbolicLink(root) then
        Right(Some("jar:" + Hashing.sha256Hex(Files.readAllBytes(root))))
      else if Files.isDirectory(root) then
        directoryLinkFinding(root, "") match
          case Some(e) => Left(e)
          case None    =>
            val any = Using.resource(Files.walk(root))(s => s.anyMatch(p => Files.isRegularFile(p)))
            if !any then Right(None)
            else filesAt(root, "").map(fs => Some("dir:" + digestOf("er-code-digest-v5/dir", fs)))
      else if Files.isSymbolicLink(root) then Left(s"library root $root is a symbolic link")
      else Right(None)
    catch case NonFatal(e) => Left(s"library root $root: ${e.getClass.getSimpleName}")

  /** Every library root of `layers` (er-code-digest-v5): every distinct existing classpath root of
    * the chain that is NOT a module or core tree root, with its key. These are ALL runtime
    * dependencies actually on the classpath (third-party jars, other directories), not a set of
    * anchor classes. Missing entries provide nothing and are skipped.
    */
  def libraryRoots(
      layers: Vector[LoaderLayer],
      moduleRoots: Vector[Path],
      coreRoots: Vector[Path]
  ): Either[String, Vector[(Path, String)]] =
    val roots = layers
      .flatMap(_.roots)
      .distinct
      .filterNot(r => moduleRoots.contains(r) || coreRoots.contains(r))
      .filter(r => Files.exists(r, LinkOption.NOFOLLOW_LINKS))
    sequence(roots.map(r => libraryRootKey(r).map(k => k.map(r -> _)))).map(_.flatten)

  /** The files of a module or core root OUTSIDE the module and core prefixes (er-code-digest-v6,
    * ER-9c finding 8a): for example the test-engineer classes in the test JVM's test-classes root,
    * a jar manifest, core's `reference.conf`, or any class someone placed there. They are hashed
    * into the library digest as `rest:<digest>` (location independent), and every such `.class`
    * file must resolve, through `loader`, to exactly one classpath location inside that root
    * (shadowing check). None when the root has no such file.
    */
  def restOfRootKey(loader: ClassLoader, root: Path): Either[String, Option[String]] =
    filesAt(root, "").flatMap { all =>
      val rest = all.filterNot((n, _) => n.startsWith(ModulePrefix) || n.startsWith(CorePrefix))
      if rest.isEmpty then Right(None)
      else
        noShadowing(loader, root, rest.map(_._1)).map(_ =>
          Some("rest:" + digestOf("er-code-digest-v6/rest", rest))
        )
    }

  /** The library digest (er-code-digest-v6): `er-code-digest-v6/library-roots` over the SORTED keys
    * of [[libraryRoots]] and of the rest of every module and core root ([[restOfRootKey]]),
    * location independent. Each of the [[LibraryAnchors]] must be loaded from a library root (a
    * sanity check, not the hashed set).
    */
  private def libraries(
      loader: ClassLoader,
      layers: Vector[LoaderLayer],
      moduleRoots: Vector[Path],
      coreRoots: Vector[Path]
  ): Either[String, (String, Vector[(Path, String)])] =
    for
      roots <- libraryRoots(layers, moduleRoots, coreRoots)
      rests <- sequence(
        (moduleRoots ++ coreRoots).distinct.map(r => restOfRootKey(loader, r).map(_.map(r -> _)))
      ).map(_.flatten)
      classes <- sequence(LibraryAnchors.map(load))
      anchorRoots <- sequence(classes.map(codeSourceOf))
      _ <- anchorRoots.find(r => !roots.exists(_._1 == r)) match
        case Some(r) => Left(s"a library anchor is loaded from $r, not a hashed library root")
        case None    => Right(())
    yield (
      Hashing.digest(
        "er-code-digest-v6/library-roots",
        (roots ++ rests).map(_._2).sorted(using CodePointOrder.ordering)*
      ),
      roots ++ rests
    )

  /** JVM options that change the code that runs without changing the classpath (ER-9c finding 8b):
    * agents, module patching or module paths, and any boot class path option. Refused for the
    * running identity (the forked runtime uses none of them).
    */
  val RefusedJvmOptionPrefixes: Vector[String] = Vector(
    "-javaagent",
    "-agentlib",
    "-agentpath",
    "--patch-module",
    "-Xbootclasspath",
    "--module-path",
    "--upgrade-module-path",
    "-Djava.system.class.loader"
  )

  /** Findings for refused JVM input arguments (empty means none). `-p` alone is the short form of
    * `--module-path`.
    */
  def jvmArgumentFindings(args: Vector[String]): Vector[String] =
    args.filter(a => a == "-p" || RefusedJvmOptionPrefixes.exists(a.startsWith)).map { a =>
      s"JVM option ${a.takeWhile(c => c != '=' && c != ':')} changes the running code outside " +
        "the hashed classpath (refused)"
    }

  /** The digest of the JVM input arguments (RECORDED, never compared: heap size or temporary
    * directories may legitimately differ; the refused options above are what matter).
    */
  def jvmArgumentsDigestOf(args: Vector[String]): String =
    Hashing.digest("er-code-digest-v6/jvm-arguments", args*)

  private def jvmInputArguments: Either[String, Vector[String]] =
    try
      Right(
        java.lang.management.ManagementFactory.getRuntimeMXBean.getInputArguments.asScala.toVector
      )
    catch case NonFatal(e) => Left(s"JVM input arguments unavailable (${e.getClass.getSimpleName})")

  /** The JVM input arguments of this JVM, checked: Left when a refused option is present. */
  private lazy val jvmArguments: Either[String, Vector[String]] =
    jvmInputArguments.flatMap(a =>
      jvmArgumentFindings(a) match
        case Vector() => Right(a)
        case fs       => Left(fs.mkString("; "))
    )

  /** The recorded JVM-arguments digest of this JVM (ER-9c; informational). */
  def jvmArgumentsDigest(): Either[String, String] = jvmArguments.map(jvmArgumentsDigestOf)

  /** The digest of the module code that is running now. */
  def moduleCodeDigest(): Either[String, String] = running.map(_._1)

  /** The digest of the core code that is running now (every `scholarchain/core/` file). */
  def coreCodeDigest(): Either[String, String] = running.map(_._2)

  /** The digest of the third-party runtime libraries that are running now. */
  def libraryDigest(): Either[String, String] = running.map(_._3)

  /** The digest of the configuration resources visible to core's ConfigLoader now (ER-7). */
  def configResourceDigest(): Either[String, String] = running.map(_._4)

  /** The classpath roots of the running module and core code (ER-8): every root of the running
    * loader chain that holds a module (resp. core) file. Exposed for audit and tests.
    */
  def runningRoots(): Either[String, (Vector[Path], Vector[Path])] =
    for
      layers <- loaderChain(classOf[CodeIdentity].getClassLoader)
      m <- treeRoots(layers, ModulePrefix)
      c <- treeRoots(layers, CorePrefix)
    yield (m, c)

  private val ConfigLoaderClass = "scholarchain.core.config.ConfigLoader$"

  /** The ONLY loader chain the production running identity accepts (ER-8b ruling, applied in ER-8c
    * F2): the verified forked runtime, JDK application loader > JDK platform loader > bootstrap.
    */
  val SupportedChain: Vector[String] = Vector(AppLoaderClass, PlatformLoaderClass, "bootstrap")

  /** Computed once per JVM: the digests of the loaded code over ANY enumerable chain (including an
    * exact `java.net.URLClassLoader` layer), with the chain's loader types. ANALYSIS ONLY: the
    * production identity ([[running]]) additionally requires [[SupportedChain]].
    */
  private lazy val analysed: Either[
    String,
    ((String, String, String, String), Vector[String], Vector[(String, String, String)])
  ] =
    try
      val moduleLoader = classOf[CodeIdentity].getClassLoader
      for
        moduleRoot <- codeSourceOf(classOf[CodeIdentity])
        _ <- Either.cond(
          !classOf[CodeIdentity].getModule.isNamed,
          (),
          "the module code is in a named module (module layers are not enumerated)"
        )
        layers <- loaderChain(moduleLoader)
        _ <- agreementFindings(moduleLoader, layers) match
          case Vector() => Right(())
          case errs     =>
            Left(
              s"the class loader chain cannot be enumerated: ${errs.size} finding(s), " +
                errs.take(3).mkString("; ")
            )
        mc <- moduleAndCore(moduleLoader, moduleRoot, layers)
        modRoots <- treeRoots(layers, ModulePrefix)
        coreRoots <- treeRoots(layers, CorePrefix)
        lib <- libraries(moduleLoader, layers, modRoots, coreRoots)
        cfg <- load(ConfigLoaderClass).flatMap(k => configResourcesDigestOf(k.getClassLoader))
      yield (
        (mc._1, mc._2, lib._1, cfg),
        layers.map(_.loaderClass),
        modRoots.map(r => ("module", r.toString, "")) ++
          coreRoots.map(r => ("core", r.toString, "")) ++
          lib._2.map((r, k) => (if k.startsWith("rest:") then "rest" else "library", r.toString, k))
      )
    catch case NonFatal(e) => Left(s"code digest: ${e.getClass.getSimpleName}")

  /** The classpath roots the identity hashed: (kind, path, library key) for module, core and
    * library roots. Audit output only (`RunResolution` prints it); never part of the identity.
    */
  def runningLayout(): Either[String, Vector[(String, String, String)]] =
    analysed.map(_._3)

  /** The JDK that runs the code (vendor and runtime version), RECORDED for information only
    * (`er.jdk`): the JDK is not hashed (er-code-digest-v6 does not cover the platform and bootstrap
    * classes of the runtime image; they are outside every classpath root).
    */
  def jdkDescription: String =
    val vendor = System.getProperty("java.vendor", "unknown")
    s"$vendor ${System.getProperty("java.runtime.version", "unknown")}"

  /** The production running identity (computed once per JVM): [[analysed]] over EXACTLY the
    * [[SupportedChain]]; any other enumerable arrangement (for example an exact URLClassLoader
    * layer) is refused, so it can never be recorded or verified.
    */
  private lazy val running: Either[String, (String, String, String, String)] =
    analysed.flatMap { (digests, chain, _) =>
      Either
        .cond(
          chain == SupportedChain,
          digests,
          s"the class loader chain [${chain.mkString(" > ")}] is not the supported runtime chain " +
            s"[${SupportedChain.mkString(" > ")}] (forked JDK application class loader only)"
        )
        .flatMap(d => jvmArguments.map(_ => d))
    }

  /** ANALYSIS HELPER (tests and audit only; ER-8c F2): the identity the running code WOULD have
    * over any enumerable chain, without the [[SupportedChain]] requirement. It is never accepted:
    * runs, calibration, freeze and held-out use [[current]] / [[runningFindings]] only.
    */
  def analysisIdentity(codeRevision: String, treeState: String): Either[String, CodeIdentity] =
    analysed.map { case ((m, c, l, cfg), _, _) =>
      CodeIdentity(codeRevision, treeState, m, Method, c, l, cfg)
    }

  /** The identity of the running code with the caller's revision and attested tree state. */
  def current(codeRevision: String, treeState: String): Either[Vector[String], CodeIdentity] =
    val errs = Vector(
      Option.when(!codeRevision.matches("[0-9a-f]{40}"))("code revision must be a 40-hex git SHA"),
      Option.when(!TreeStates(treeState))(s"tree state must be one of clean, dirty, unknown")
    ).flatten
    if errs.nonEmpty then Left(errs)
    else
      running.left
        .map(Vector(_))
        .map((m, c, l, cfg) =>
          CodeIdentity(
            codeRevision,
            treeState,
            m,
            Method,
            c,
            l,
            cfg,
            jvmArgumentsDigest().getOrElse("")
          )
        )

  /** Findings when `c` is not the running code (method and all four digests). The caller-supplied
    * revision and tree state are not compared here: the binding never depends on them. When the
    * running identity cannot be computed (for example a shadowed class, additional module code in a
    * root that cannot be enumerated, or an unknown class loader), that is the finding.
    */
  def runningFindings(c: CodeIdentity): Vector[String] =
    running match
      case Left(e)               => Vector(e)
      case Right((m, k, l, cfg)) =>
        Vector(
          Option.when(c.method != Method)(
            s"the code identity uses another digest method (${c.method.takeWhile(_ != ':')}, " +
              s"not $MethodId)"
          ),
          Option.when(c.moduleCodeDigest != m)(
            s"the running module code (digest $m) is not the recorded module code " +
              s"(${c.moduleCodeDigest})"
          ),
          Option.when(c.coreCodeDigest != k)(
            s"the running core code (digest $k) is not the recorded core code " +
              s"(${if c.coreCodeDigest.isEmpty then "none" else c.coreCodeDigest})"
          ),
          Option.when(c.libraryDigest != l)(
            s"the running libraries (digest $l) are not the recorded libraries " +
              s"(${if c.libraryDigest.isEmpty then "none" else c.libraryDigest})"
          ),
          Option.when(c.configResourceDigest != cfg)(
            s"the configuration resources visible now (reference.conf / application.*, digest " +
              s"$cfg) are not the recorded ones " +
              s"(${if c.configResourceDigest.isEmpty then "none" else c.configResourceDigest})"
          )
        ).flatten

/** The digest of the module-local extra identifiers of a run (gap G7; empty in real runs). */
object ExtrasDigest:
  def of(extras: Vector[ExtraIdentifier]): String =
    val lines = extras
      .map(e =>
        s"${e.ref.value}\u0001${e.scheme}\u0001${e.raw}\u0001${e.source}" +
          e.sourceRecordId.fold("")(r => s"\u0001$r")
      )
      .sorted(using CodePointOrder.ordering)
    Hashing.digest("er-extra-identifiers-v1", lines*)

  val Empty: String = of(Vector.empty)
