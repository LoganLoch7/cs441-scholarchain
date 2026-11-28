package scholarchain.hadoop.pipeline

import java.nio.charset.StandardCharsets.UTF_8
import java.nio.file.{Files, LinkOption, Path}
import java.security.MessageDigest

import scala.jdk.CollectionConverters.*
import scala.util.control.NonFatal

import scholarchain.core.id.Hashing

/** Result of checking the executing code against the build record. */
enum ArtifactStatus:
  /** Executing class bytes equal the record, no managed inputs, record inputs equal HEAD objects.
    */
  case Verified

  /** Checked and found different (stale classes, foreign repository, malformed record, ...). */
  case Failed

  /** Could not be checked (code source is a jar, no record, git objects unreadable). */
  case Unavailable

  def label: String = this match
    case Verified    => "verified"
    case Failed      => "failed"
    case Unavailable => "unavailable"

/** @param classesSha256
  *   digest of the executing class roots, computed at run time
  *   ([[ArtifactVerification.ClassesMethod]]); None when a code source is not a directory
  * @param buildRecordSha256
  *   SHA-256 of the build record bytes read from the executing hadoop class root; None when absent
  */
final case class ArtifactVerification(
    status: ArtifactStatus,
    reasons: Vector[String],
    classesSha256: Option[String],
    buildRecordSha256: Option[String]
):
  def problems: Vector[String] =
    val b = Vector.newBuilder[String]
    if (status == ArtifactStatus.Verified) != reasons.isEmpty then
      b += s"code.artifactVerification ${status.label} contradicts ${reasons.size} reasons"
    if status == ArtifactStatus.Verified && (classesSha256.isEmpty || buildRecordSha256.isEmpty)
    then b += "a verified artifact needs the class-root and build-record digests"
    (classesSha256 ++ buildRecordSha256).foreach(h =>
      if !CodeProvenance.Hex64.matches(h) then b += s"artifact digest '$h' must be 64 hex"
    )
    b.result()

object ArtifactVerification:
  val ClassesMethod: String =
    "sha256 over the sorted lines '<core|hadoop>/<path> <sha256>\\n' of every regular file under " +
      "the executing core and hadoop class roots, build record excluded"

/** Checks the executing code against `--repo` at `head`. */
trait ArtifactVerifier:
  def verify(repo: Path, head: String): ArtifactVerification

/** The class directories the entry point executes from.
  *
  * @param shadowCheck
  *   the class loader that loaded the entry point: every recorded `.class` file must resolve
  *   through it to the verified root (no earlier class-path entry shadows a verified class). None
  *   for injected test roots that no class loader serves.
  */
final case class ExecutingRoots(core: Path, hadoop: Path, shadowCheck: Option[ClassLoader] = None)

object ExecutingRoots:
  /** The code-source directory of `cls`; Left when it is a jar or anything but a directory. */
  def codeSource(cls: Class[?]): Either[String, Path] =
    val url =
      try
        Option(cls.getProtectionDomain)
          .flatMap(pd => Option(pd.getCodeSource))
          .flatMap(cs => Option(cs.getLocation))
      catch case NonFatal(e) => return Left(s"code source of ${cls.getName}: $e")
    url match
      case None    => Left(s"${cls.getName} has no code source")
      case Some(u) =>
        try
          val p = Path.of(u.toURI)
          if !Files.isDirectory(p) then
            Left(
              s"the code source of ${cls.getName} is not a directory ($u); a jar or assembly " +
                "cannot be compared with the build record"
            )
          else
            val real = p.toRealPath()
            val own = real.resolve(cls.getName.replace('.', '/') + ".class")
            if Files.isRegularFile(own, LinkOption.NOFOLLOW_LINKS) then Right(real)
            else Left(s"${cls.getName} is not a class file under its code source $real")
        catch case NonFatal(e) => Left(s"code source of ${cls.getName} ($u): $e")

  /** The roots of the classes `core` (a core class) and `hadoop` (a hadoop class) were loaded from.
    */
  def of(core: Class[?], hadoop: Class[?]): Either[String, ExecutingRoots] =
    for
      c <- codeSource(core)
      h <- codeSource(hadoop)
    yield ExecutingRoots(c, h, Option(hadoop.getClassLoader))

/** One record input: repository-relative path, kind, git blob id and SHA-256. */
final case class RecordInput(path: String, kind: String, gitBlobSha1: String, sha256: String)

/** One recorded class root: project, marker class and every regular file (path -> sha256). */
final case class RecordClassRoot(project: String, marker: String, files: Map[String, String])

/** Build record `scholarchain-build-provenance-v1` as written by the build (build-engineer). */
final case class BuildRecord(
    inputs: Vector[RecordInput],
    inputRoots: Vector[String],
    exactFiles: Vector[String],
    globs: Vector[(String, String)],
    managedInputs: Vector[String],
    classRoots: Vector[RecordClassRoot]
):
  /** Is `path` covered by the record's rules (under an input root, or a build-pattern match)? */
  def underInputRoots(path: String): Boolean = inputRoots.exists(r => path.startsWith(r + "/"))

  def matchesBuildPattern(path: String): Boolean =
    exactFiles.contains(path) || globs.exists { (dir, suffix) =>
      path.startsWith(dir + "/") && {
        val name = path.substring(dir.length + 1)
        !name.contains('/') && name.endsWith(suffix)
      }
    }

  def classRoot(project: String): Option[RecordClassRoot] = classRoots.find(_.project == project)

object BuildRecord:
  val Schema = "scholarchain-build-provenance-v1"
  val Project = "hadoop"
  val RecordRelPath = "META-INF/scholarchain/build-provenance-hadoop.json"

  // The contract the verifier holds the record to (successor candidate c6 plan, "Build record"):
  // a record whose rules are narrower (fewer roots or patterns) could hide HEAD files, so any
  // difference from these values is a failure, not a different reading.
  val InputRoots: Vector[String] = Vector(
    "modules/core/src/main/resources",
    "modules/core/src/main/scala",
    "modules/hadoop/src/main/resources",
    "modules/hadoop/src/main/scala"
  )
  val ExactFiles: Vector[String] =
    Vector("build.sbt", "dependency-ledger/versions.properties", "project/build.properties")
  val Globs: Vector[(String, String)] = Vector(
    "project" -> ".sbt",
    "project" -> ".scala",
    "project/project" -> ".sbt",
    "project/project" -> ".scala"
  )
  val Markers: Map[String, String] = Map(
    "core" -> "scholarchain/core/id/RunId$package$RunId$.class",
    "hadoop" -> "scholarchain/hadoop/RunIngestion.class"
  )
  val Kinds: Set[String] = Set("source", "resource", "build")

  private val TopKeys =
    Set("schema", "project", "inputs", "inputRoots", "buildPatterns", "managedInputs", "classRoots")

  /** Parses and validates the record against the contract; Left lists every problem found. */
  def parse(bytes: Array[Byte]): Either[String, BuildRecord] =
    try
      val j = ujson.read(new String(bytes, UTF_8))
      val o = j.obj
      val errs = Vector.newBuilder[String]
      if o.keySet.toSet != TopKeys then
        errs += s"record keys ${o.keySet.toVector.sorted.mkString(",")} are not ${TopKeys.toVector.sorted.mkString(",")}"
      if o.get("schema").map(_.str) != Some(Schema) then errs += s"schema is not $Schema"
      if o.get("project").map(_.str) != Some(Project) then errs += s"project is not $Project"
      val inputs = o("inputs").arr.toVector.map { e =>
        val m = e.obj
        if m.keySet.toSet != Set("path", "kind", "gitBlobSha1", "sha256") then
          errs += s"input entry keys ${m.keySet.mkString(",")}"
        RecordInput(m("path").str, m("kind").str, m("gitBlobSha1").str, m("sha256").str)
      }
      val roots = o("inputRoots").arr.toVector.map(_.str)
      val bp = o("buildPatterns").obj
      if bp.keySet.toSet != Set("exactFiles", "globs", "rule") then
        errs += s"buildPatterns keys ${bp.keySet.mkString(",")}"
      val exact = bp("exactFiles").arr.toVector.map(_.str)
      val globs = bp("globs").arr.toVector.map { g =>
        val m = g.obj
        if m.get("recursive").map(_.bool) != Some(false) then
          errs += s"glob ${m.get("glob").map(_.str).getOrElse("?")} is not non-recursive"
        val dir = m("directory").str
        val suffix = m("nameSuffix").str
        if m.get("glob").map(_.str) != Some(s"$dir/*$suffix") then
          errs += s"glob text of $dir/*$suffix differs"
        dir -> suffix
      }
      val managed = o("managedInputs").arr.toVector.map(_.str)
      val classRoots = o("classRoots").arr.toVector.map { c =>
        val m = c.obj
        val files = m("files").arr.toVector.map(f => f.obj("path").str -> f.obj("sha256").str)
        val paths = files.map(_._1)
        if paths.distinct.size != paths.size then
          errs += s"class root ${m("project").str} lists a path twice"
        files.foreach { (p, h) =>
          if !validPath(p) then errs += s"class file path '$p' is not a clean relative path"
          if !CodeProvenance.Hex64.matches(h) then errs += s"class file $p sha256 is not 64 hex"
        }
        RecordClassRoot(m("project").str, m("marker").str, files.toMap)
      }
      val r = BuildRecord(inputs, roots, exact, globs, managed, classRoots)
      errs ++= contractProblems(r)
      val e = errs.result()
      if e.isEmpty then Right(r) else Left(e.mkString("; "))
    catch case NonFatal(e) => Left(s"malformed build record: $e")

  private def validPath(p: String): Boolean =
    p.nonEmpty && !p.startsWith("/") && !p.contains('\\') && !p.contains('\u0000') &&
      p.split("/", -1).forall(s => s.nonEmpty && s != "." && s != "..")

  /** Differences between the record's rules and the contract, and inputs outside their rules. */
  def contractProblems(r: BuildRecord): Vector[String] =
    val b = Vector.newBuilder[String]
    if r.inputRoots.sorted != InputRoots then
      b += s"inputRoots ${r.inputRoots.mkString(",")} differ from the contract"
    if r.exactFiles.sorted != ExactFiles then
      b += s"buildPatterns.exactFiles ${r.exactFiles.mkString(",")} differ from the contract"
    if r.globs.sorted != Globs.sorted then
      b += s"buildPatterns.globs ${r.globs.mkString(",")} differ from the contract"
    if r.classRoots.map(c => c.project -> c.marker).sorted != Markers.toVector.sorted then
      b += s"classRoots ${r.classRoots.map(c => s"${c.project}:${c.marker}").mkString(",")} " +
        "differ from the contract (exactly core and hadoop with their markers)"
    r.classRoots.foreach(c =>
      if !c.files.contains(c.marker) then b += s"marker ${c.marker} is not a recorded file"
    )
    val paths = r.inputs.map(_.path)
    if paths.distinct.size != paths.size then b += "an input path is listed twice"
    r.inputs.foreach { i =>
      if !validPath(i.path) then b += s"input path '${i.path}' is not a clean relative path"
      if !Kinds(i.kind) then b += s"input ${i.path} has kind '${i.kind}'"
      if !CodeProvenance.Sha40.matches(i.gitBlobSha1) then b += s"input ${i.path} blob id malformed"
      if !CodeProvenance.Hex64.matches(i.sha256) then b += s"input ${i.path} sha256 malformed"
      val ok = i.kind match
        case "build" => r.matchesBuildPattern(i.path)
        case _       => r.underInputRoots(i.path)
      if !ok then b += s"${i.kind} input ${i.path} is outside the record's rules"
    }
    ExactFiles.filterNot(paths.contains).foreach(f => b += s"build file $f is not an input")
    b.result()

/** One entry of `git ls-tree -r -z --full-tree`: mode, type, object id. */
final case class TreeEntry(mode: String, kind: String, oid: String)

object LsTreeZ:
  /** `MODE SP TYPE SP OID TAB PATH NUL` entries -> path -> entry. */
  def parse(out: Array[Byte]): Either[String, Map[String, TreeEntry]] =
    val tokens = NulTokens.split(out)
    val parsed = tokens.map { t =>
      val tab = t.indexOf('\t')
      val meta = if tab < 0 then Array.empty[String] else t.substring(0, tab).split(' ')
      if tab < 0 || meta.length != 3 then Left(s"unexpected ls-tree entry '${t.take(80)}'")
      else Right(t.substring(tab + 1) -> TreeEntry(meta(0), meta(1), meta(2)))
    }
    parsed.collectFirst { case Left(e) => e } match
      case Some(e) => Left(e)
      case None    => Right(parsed.collect { case Right(kv) => kv }.toMap)

/** Run-time verification of the executing artifact (successor candidate c6 plan, "Run-time
  * verification", steps 1-4). Every step runs where possible, so the result lists every reason:
  *   1. code sources: `roots` must be directories (else `unavailable`); the record is read from
  *      `recordLocation` (default:
  *      `<hadoop root>/META-INF/scholarchain/build-provenance-hadoop.json`, never a caller-supplied
  *      path);
  *   2. executing bytes: every regular file under both roots (record excluded) hashed; the set and
  *      every SHA-256 must equal the record's `classRoots` exactly; symbolic links and non-regular
  *      files fail; with `shadowCheck`, every recorded `.class` must resolve through the loader to
  *      the verified root;
  *   3. `managedInputs` must be empty;
  *   4. git objects: `git -C REPO ls-tree -r -z --full-tree HEAD` (read-only; [[GitCommand]]):
  *      every record input must be a regular blob at HEAD with the same blob id, and every HEAD
  *      path under `inputRoots` or matching `buildPatterns` must be a record input.
  * `head` is the commit the probe read, so the comparison and the recorded `code.gitHead` agree.
  */
final class BuildRecordVerifier(
    roots: Either[String, ExecutingRoots],
    recordLocation: Option[Path] = None,
    git: GitCommand = GitCommand()
) extends ArtifactVerifier:
  import BuildRecordVerifier.*

  def verify(repo: Path, head: String): ArtifactVerification =
    roots match
      case Left(e)  => ArtifactVerification(ArtifactStatus.Unavailable, Vector(e), None, None)
      case Right(r) => verifyRoots(r, repo, head)

  private def verifyRoots(r: ExecutingRoots, repo: Path, head: String): ArtifactVerification =
    val failed = Vector.newBuilder[String]
    val unavailable = Vector.newBuilder[String]
    val coreFiles = hashRoot(r.core, None)
    val hadoopFiles = hashRoot(r.hadoop, Some(BuildRecord.RecordRelPath))
    coreFiles.left.foreach(e => failed += s"executing classes differ from the build record: $e")
    hadoopFiles.left.foreach(e => failed += s"executing classes differ from the build record: $e")
    val classesSha = for c <- coreFiles.toOption; h <- hadoopFiles.toOption
    yield classesDigest(c, h)
    val location = recordLocation.getOrElse(r.hadoop.resolve(BuildRecord.RecordRelPath))
    val recordBytes =
      try
        if Files.isRegularFile(location, LinkOption.NOFOLLOW_LINKS) then
          Right(Files.readAllBytes(location))
        else Left(s"no build record at $location")
      catch case NonFatal(e) => Left(s"build record $location: $e")
    recordBytes.left.foreach(unavailable += _)
    val record = recordBytes.toOption.map(BuildRecord.parse)
    record.foreach(_.left.foreach(e => failed += s"build record rejected: $e"))
    record.flatMap(_.toOption).foreach { rec =>
      for c <- coreFiles.toOption; h <- hadoopFiles.toOption do
        failed ++= classDifferences(rec, c, h)
      r.shadowCheck.foreach(l => failed ++= shadowed(rec, r, l))
      if rec.managedInputs.nonEmpty then
        failed += s"managed (generated) inputs present: ${sample(rec.managedInputs)}"
      headEntries(repo, head) match
        case Left(e)  => unavailable += s"git objects at HEAD $head could not be read: $e"
        case Right(t) => failed ++= headDifferences(rec, t)
    }
    val f = failed.result()
    val u = unavailable.result()
    val status =
      if f.nonEmpty then ArtifactStatus.Failed
      else if u.nonEmpty then ArtifactStatus.Unavailable
      else ArtifactStatus.Verified
    ArtifactVerification(status, f ++ u, classesSha, recordBytes.toOption.map(Hashing.sha256Hex))

  private def headEntries(repo: Path, head: String): Either[String, Map[String, TreeEntry]] =
    if !CodeProvenance.Sha40.matches(head) then Left(s"HEAD '$head' is not 40 hex")
    else
      val dir =
        try repo.toRealPath()
        catch case NonFatal(e) => return Left(s"repository $repo: $e")
      git
        .run(Vector("-C", dir.toString, "ls-tree", "-r", "-z", "--full-tree", head))
        .flatMap(LsTreeZ.parse)

object BuildRecordVerifier:
  private val NoFollow = LinkOption.NOFOLLOW_LINKS

  private def sample(xs: Iterable[String]): String =
    val v = xs.toVector.sorted
    v.take(5).mkString(", ") + (if v.size > 5 then s" (+${v.size - 5} more)" else "")

  /** Streams one file's SHA-256 without following links. */
  def sha256(p: Path): String =
    val md = MessageDigest.getInstance("SHA-256")
    val in = Files.newInputStream(p, NoFollow)
    try
      val buf = new Array[Byte](65536)
      var n = in.read(buf)
      while n >= 0 do
        md.update(buf, 0, n)
        n = in.read(buf)
    finally in.close()
    md.digest().map(b => f"${b & 0xff}%02x").mkString

  /** Every regular file under `root` (relative '/'-path -> sha256), `exclude` left out; Left on a
    * symbolic link or a non-regular file.
    */
  def hashRoot(root: Path, exclude: Option[String]): Either[String, Map[String, String]] =
    try
      val real = root.toRealPath()
      val walk = Files.walk(real)
      try
        val files = Map.newBuilder[String, String]
        val bad = Vector.newBuilder[String]
        walk.iterator.asScala.filter(_ != real).foreach { p =>
          val rel = real.relativize(p).iterator.asScala.map(_.toString).mkString("/")
          if Files.isSymbolicLink(p) then bad += s"symbolic link $rel in $real"
          else if Files.isDirectory(p, NoFollow) || exclude.contains(rel) then ()
          else if Files.isRegularFile(p, NoFollow) then files += rel -> sha256(p)
          else bad += s"non-regular file $rel in $real"
        }
        val b = bad.result()
        if b.nonEmpty then Left(sample(b)) else Right(files.result())
      finally walk.close()
    catch case NonFatal(e) => Left(s"class root $root: $e")

  def classesDigest(core: Map[String, String], hadoop: Map[String, String]): String =
    val lines =
      core.toVector.map((p, h) => s"core/$p $h\n") ++ hadoop.toVector.map((p, h) =>
        s"hadoop/$p $h\n"
      )
    Hashing.sha256Hex(lines.sorted.mkString.getBytes(UTF_8))

  /** Executing class-root files vs the record: same set, same SHA-256 (stale compiled code). */
  def classDifferences(
      rec: BuildRecord,
      core: Map[String, String],
      hadoop: Map[String, String]
  ): Vector[String] =
    Vector("core" -> core, "hadoop" -> hadoop).flatMap { (project, actual) =>
      val recorded = rec.classRoot(project).map(_.files).getOrElse(Map.empty)
      val missing = recorded.keySet -- actual.keySet
      val extra = actual.keySet -- recorded.keySet
      val changed = recorded.collect { case (p, h) if actual.get(p).exists(_ != h) => p }
      Vector(
        Option.when(missing.nonEmpty)(s"recorded but not executing: ${sample(missing)}"),
        Option.when(extra.nonEmpty)(s"executing but not recorded: ${sample(extra)}"),
        Option.when(changed.nonEmpty)(s"bytes differ: ${sample(changed)}")
      ).flatten.map(d => s"executing classes differ from the build record ($project root): $d")
    }

  /** Recorded `.class` files that the loader resolves outside the verified root. */
  def shadowed(rec: BuildRecord, roots: ExecutingRoots, loader: ClassLoader): Vector[String] =
    val off = Vector("core" -> roots.core, "hadoop" -> roots.hadoop).flatMap { (project, root) =>
      rec.classRoot(project).toVector.flatMap(_.files.keys).filter(_.endsWith(".class")).flatMap {
        rel =>
          val where = Option(loader.getResource(rel))
          val same = where.exists(u =>
            try
              u.getProtocol == "file" &&
                Path.of(u.toURI).toRealPath() == root.resolve(rel).toRealPath()
            catch case NonFatal(_) => false
          )
          Option.unless(same)(s"$rel (${where.fold("not found")(_.toString)})")
      }
    }
    Option
      .when(off.nonEmpty)(
        s"executing classes differ from the build record: loaded from outside the verified roots: " +
          sample(off)
      )
      .toVector

  /** Record inputs vs the git tree at HEAD (foreign repository, stale build). */
  def headDifferences(rec: BuildRecord, tree: Map[String, TreeEntry]): Vector[String] =
    val regular = Set("100644", "100755")
    val recorded = rec.inputs.map(i => i.path -> i).toMap
    val missing = recorded.keys.filterNot(tree.contains)
    val notFile =
      recorded.keys.filter(p => tree.get(p).exists(e => e.kind != "blob" || !regular(e.mode)))
    val changed = recorded.values.collect {
      case i if tree.get(i.path).exists(e => e.kind == "blob" && e.oid != i.gitBlobSha1) => i.path
    }
    val unrecorded = tree.keys.filter(p =>
      (rec.underInputRoots(p) || rec.matchesBuildPattern(p)) && !recorded.contains(p)
    )
    Vector(
      Option.when(missing.nonEmpty)(s"inputs absent at HEAD: ${sample(missing)}"),
      Option.when(notFile.nonEmpty)(s"inputs not regular files at HEAD: ${sample(notFile)}"),
      Option.when(changed.nonEmpty)(s"blob ids differ: ${sample(changed)}"),
      Option.when(unrecorded.nonEmpty)(
        s"tracked at HEAD but not build inputs: ${sample(unrecorded)}"
      )
    ).flatten.map(d => s"build inputs differ from HEAD: $d")
