package scholarchain.hadoop.pipeline

import java.io.{ByteArrayOutputStream, InputStream}
import java.nio.charset.StandardCharsets.UTF_8
import java.nio.file.{Files, Path}
import java.util.concurrent.TimeUnit

import scala.util.control.NonFatal

import scholarchain.core.id.Hashing

/** Cleanliness of the git work tree named by `--repo` (repository state only; it says nothing about
  * which code is executing, see [[ArtifactVerification]]).
  */
enum TreeState:
  case Clean, Dirty

  def label: String = this match
    case Clean => "clean"
    case Dirty => "dirty"

/** What git reports about a work tree, read-only.
  *
  * @param head
  *   `git rev-parse --verify HEAD` (40 hex)
  * @param statusEntries
  *   number of entries of `git status --porcelain=v1 -z --untracked-files=all` (modified, staged,
  *   deleted, renamed and untracked paths; ignored paths are not listed)
  * @param statusSha256
  *   SHA-256 of that raw status output: it identifies WHICH paths differ, not their contents
  * @param hiddenFlagEntries
  *   number of index entries of `git ls-files -v -z` whose tag is not `H`: assume-unchanged
  *   (lowercase tag) and skip-worktree (`S`/`s`) entries, which `git status` does not show, and any
  *   other non-`H` tag (conservative). Such an entry makes the tree NOT clean.
  * @param hiddenFlagsSha256
  *   SHA-256 of those entries (`TAG SP PATH NUL` each, in git's order)
  */
final case class GitState(
    head: String,
    statusEntries: Int,
    statusSha256: String,
    hiddenFlagEntries: Int = 0,
    hiddenFlagsSha256: String = CodeProvenance.EmptySha256
):
  def treeState: TreeState =
    if statusEntries == 0 && hiddenFlagEntries == 0 then TreeState.Clean else TreeState.Dirty

/** Reads the [[GitState]] of a work tree. */
trait GitProbe:
  def probe(repo: Path): Either[String, GitState]

/** What a run may claim about its code. */
enum ProvenanceLevel:
  /** The executing class bytes equal a build record whose inputs equal the git objects at HEAD, and
    * the work tree is clean (no status entries, no hidden index flags).
    */
  case VerifiedClean

  /** Anything else; run only through the explicit `--allow-dirty-tree true` route. */
  case Unverified

  def label: String = this match
    case VerifiedClean => "verified-clean"
    case Unverified    => "unverified"

/** The code identity recorded in a run's manifest parameters (`code.*`).
  *
  * Two independent facts are recorded:
  *   - REPOSITORY state (`treeState` = `code.treeState` = `code.repositoryState`): whether git
  *     reports the `--repo` work tree unmodified, counting hidden index flags; it is never `clean`
  *     with a status entry or a hidden flag;
  *   - ARTIFACT verification (`artifact`): whether the executing class bytes equal the build record
  *     and the record's inputs equal the git objects at `gitHead` ([[BuildRecordVerifier]]).
  *
  * `provenance` is [[ProvenanceLevel.VerifiedClean]] exactly when the artifact is verified AND the
  * tree is clean. Every other run is [[ProvenanceLevel.Unverified]] and needs the caller-supplied
  * `inventorySha256` (a digest computed outside this program, recorded as caller-attested, never as
  * proof); `gitHead` then does not identify the executed code.
  */
final case class CodeProvenance(
    gitHead: String,
    treeState: TreeState,
    statusEntries: Int,
    statusSha256: String,
    hiddenFlagEntries: Int,
    hiddenFlagsSha256: String,
    artifact: ArtifactVerification,
    provenance: ProvenanceLevel,
    inventorySha256: Option[String]
):
  def problems: Vector[String] =
    import CodeProvenance.{Hex64, Sha40}
    val b = Vector.newBuilder[String]
    if !Sha40.matches(gitHead) then b += "code.gitHead must be a 40-hex git SHA"
    if !Hex64.matches(statusSha256) then b += "code.statusSha256 must be 64 hex"
    if !Hex64.matches(hiddenFlagsSha256) then b += "code.hiddenFlagsSha256 must be 64 hex"
    if statusEntries < 0 || hiddenFlagEntries < 0 then b += "code entry counts must be >= 0"
    inventorySha256.foreach(h =>
      if !Hex64.matches(h) then b += "code.inventorySha256 must be 64 hex"
    )
    if (treeState == TreeState.Clean) != (statusEntries == 0 && hiddenFlagEntries == 0) then
      b += s"code.treeState ${treeState.label} contradicts $statusEntries status entries and " +
        s"$hiddenFlagEntries hidden index flags"
    b ++= artifact.problems
    val mayBeVerifiedClean =
      artifact.status == ArtifactStatus.Verified && treeState == TreeState.Clean
    if (provenance == ProvenanceLevel.VerifiedClean) != mayBeVerifiedClean then
      b += s"code.provenance ${provenance.label} contradicts artifact verification " +
        s"${artifact.status.label} and repository state ${treeState.label}"
    if provenance == ProvenanceLevel.Unverified && inventorySha256.isEmpty then
      b += "an unverified run needs a caller-supplied code inventory SHA-256"
    b.result()

  def revisionMeaning: String =
    val repo = treeState match
      case TreeState.Clean =>
        "HEAD of a work tree git reports unmodified (no status entries, no hidden index flags)"
      case TreeState.Dirty =>
        "HEAD of a MODIFIED work tree (status entries or hidden index flags)"
    provenance match
      case ProvenanceLevel.VerifiedClean =>
        s"$repo; the executing class bytes equal the build record and its inputs equal the git " +
          "objects at HEAD"
      case ProvenanceLevel.Unverified =>
        s"$repo; codeRevision does NOT identify the executed code (artifact verification " +
          s"${artifact.status.label}, see code.artifactReasons; code.inventorySha256 is " +
          "caller-supplied, not verified)"

  def parameters: Vector[(String, String)] = Vector(
    "code.gitHead" -> gitHead,
    "code.treeState" -> treeState.label,
    "code.repositoryState" -> treeState.label,
    "code.statusEntries" -> statusEntries.toString,
    "code.statusSha256" -> statusSha256,
    "code.hiddenFlagEntries" -> hiddenFlagEntries.toString,
    "code.hiddenFlagsSha256" -> hiddenFlagsSha256,
    "code.artifactVerification" -> artifact.status.label,
    "code.artifactReasons" -> (if artifact.reasons.isEmpty then "none"
                               else artifact.reasons.mkString(" | ")),
    "code.artifactClassesSha256" -> artifact.classesSha256.getOrElse("none"),
    "code.artifactClassesMethod" -> ArtifactVerification.ClassesMethod,
    "code.buildRecordSha256" -> artifact.buildRecordSha256.getOrElse("none"),
    "code.provenance" -> provenance.label,
    "code.inventorySha256" -> inventorySha256.getOrElse("none"),
    "code.inventoryAttestation" -> inventorySha256.fold("none")(_ => "caller-supplied"),
    "code.revisionMeaning" -> revisionMeaning
  )

object CodeProvenance:
  val Sha40 = "[0-9a-f]{40}".r
  val Hex64 = "[0-9a-f]{64}".r
  val EmptySha256: String = Hashing.sha256Hex(Array.emptyByteArray)

  /** The decision of the entry point. A verified artifact on a clean tree runs `verified-clean`.
    * Anything else (dirty tree, hidden index flags, artifact failed or unavailable) is refused
    * unless the caller explicitly passes `--allow-dirty-tree true` AND an inventory digest; it then
    * runs `unverified`, with the truthful repository state and artifact result.
    */
  def decide(
      state: GitState,
      artifact: ArtifactVerification,
      allowDirty: Boolean,
      inventorySha256: Option[String]
  ): Either[String, CodeProvenance] =
    val verifiedClean =
      artifact.status == ArtifactStatus.Verified && state.treeState == TreeState.Clean
    val p = CodeProvenance(
      state.head,
      state.treeState,
      state.statusEntries,
      state.statusSha256,
      state.hiddenFlagEntries,
      state.hiddenFlagsSha256,
      artifact,
      if verifiedClean then ProvenanceLevel.VerifiedClean else ProvenanceLevel.Unverified,
      inventorySha256
    )
    def why: String =
      val repo =
        if state.treeState == TreeState.Clean then "the work tree is clean"
        else
          s"the work tree is dirty (${state.statusEntries} modified, staged, deleted or " +
            s"untracked paths; ${state.hiddenFlagEntries} assume-unchanged/skip-worktree index " +
            "entries)"
      val art =
        if artifact.reasons.isEmpty then s"artifact verification ${artifact.status.label}"
        else s"artifact verification ${artifact.status.label}: ${artifact.reasons.mkString("; ")}"
      s"$repo; $art"
    if !verifiedClean && !allowDirty then
      Left(
        s"refusing to run: the code at HEAD ${state.head} cannot be recorded verified-clean ($why). " +
          "Build and run from a clean checkpoint, or pass --allow-dirty-tree true with " +
          "--code-inventory-sha256 to run labelled code.provenance=unverified."
      )
    else if !verifiedClean && inventorySha256.isEmpty then
      Left(s"--allow-dirty-tree true on an unverified run requires --code-inventory-sha256 ($why)")
    else if p.problems.nonEmpty then Left(p.problems.mkString("; "))
    else Right(p)

/** Run-level attestation recorded in the manifest parameters: the code identity and the SHA-256 of
  * the run configuration file the run was started with.
  */
final case class RunAttestation(code: CodeProvenance, runConfigSha256: String):
  def problems: Vector[String] =
    code.problems ++
      Option.unless(CodeProvenance.Hex64.matches(runConfigSha256))(
        "run.configSha256 must be 64 hex"
      )

  def parameters: Vector[(String, String)] =
    code.parameters :+ ("run.configSha256" -> runConfigSha256)

/** NUL-terminated tokens of a `-z` git output. */
private[pipeline] object NulTokens:
  def split(out: Array[Byte]): Vector[String] =
    if out.isEmpty then Vector.empty
    else
      val s = new String(out, UTF_8)
      val body = if s.endsWith("\u0000") then s.dropRight(1) else s
      body.split('\u0000').toVector

/** Count of entries in `git status --porcelain=v1 -z` output: each entry is `XY path NUL`; a rename
  * or copy (X or Y is R or C) is followed by one more NUL-terminated origin path.
  */
object PorcelainZ:
  def entries(out: Array[Byte]): Either[String, Int] =
    val tokens = NulTokens.split(out)
    var i = 0
    var n = 0
    var error: Option[String] = None
    while error.isEmpty && i < tokens.size do
      val t = tokens(i)
      if t.length < 4 || t.charAt(2) != ' ' then
        error = Some(s"unexpected status entry '${t.take(80)}'")
      else
        val xy = t.substring(0, 2)
        val renamed = xy.exists(c => c == 'R' || c == 'C')
        n += 1
        i += (if renamed then 2 else 1)
        if renamed && i > tokens.size then error = Some("rename entry without its origin path")
    error.toLeft(n)

/** Index entries of `git ls-files -v -z` (`TAG SP PATH NUL`) that `git status` may hide: every tag
  * other than `H` (lowercase = assume-unchanged, `S`/`s` = skip-worktree, and, conservatively, any
  * other tag).
  */
object LsFilesV:
  def flagged(out: Array[Byte]): Either[String, Vector[String]] =
    val tokens = NulTokens.split(out)
    tokens.find(t => t.length < 3 || t.charAt(1) != ' ') match
      case Some(bad) => Left(s"unexpected ls-files entry '${bad.take(80)}'")
      case None      => Right(tokens.filter(_.charAt(0) != 'H'))

  def digest(flagged: Vector[String]): String =
    Hashing.sha256Hex(flagged.map(_ + "\u0000").mkString.getBytes(UTF_8))

/** Runs the `git` executable with inherited `GIT_*` variables removed (GIT_DIR, GIT_WORK_TREE,
  * GIT_INDEX_FILE, ... cannot redirect it), no input, a timeout and an output bound. Every call
  * carries the global option `--no-replace-objects` (prepended to `args`), so `refs/replace` never
  * substitutes an object: rev-parse, status, ls-files and ls-tree all read the real objects
  * (removing GIT_* also removes any inherited GIT_NO_REPLACE_OBJECTS, hence the explicit option).
  * Callers pass read-only commands only.
  */
final class GitCommand(
    git: String = "git",
    timeoutSeconds: Long = 30,
    maxOutputBytes: Int = 16 * 1024 * 1024
):
  /** Runs git with `args`; stdout on exit 0, otherwise Left with the exit code and stderr. */
  def run(args: Vector[String]): Either[String, Array[Byte]] =
    val errFile =
      try Files.createTempFile("scholarchain-git-probe", ".err")
      catch case NonFatal(e) => return Left(s"git probe: $e")
    try
      val pb = new ProcessBuilder((git +: GitCommand.NoReplaceObjects +: args)*)
      val env = pb.environment()
      env.keySet.removeIf(_.startsWith("GIT_"))
      pb.redirectError(errFile.toFile)
      val p = pb.start()
      p.getOutputStream.close() // git reads no input
      val out = new ByteArrayOutputStream()
      val overflow = new java.util.concurrent.atomic.AtomicBoolean(false)
      val pump = new Thread(
        () => if !copyBounded(p.getInputStream, out, maxOutputBytes) then overflow.set(true),
        "git-probe-stdout"
      )
      pump.setDaemon(true)
      pump.start()
      val finished = p.waitFor(timeoutSeconds, TimeUnit.SECONDS)
      if !finished then
        p.destroyForcibly()
        Left(s"git ${args.mkString(" ")} did not finish within $timeoutSeconds s")
      else
        pump.join(TimeUnit.SECONDS.toMillis(timeoutSeconds))
        val err = new String(Files.readAllBytes(errFile), UTF_8).trim.take(500)
        if pump.isAlive || overflow.get then
          Left(s"git ${args.mkString(" ")}: output not read in full")
        else if p.exitValue != 0 then Left(s"git ${args.mkString(" ")} exited ${p.exitValue}: $err")
        else Right(out.toByteArray)
    catch case NonFatal(e) => Left(s"git ${args.mkString(" ")}: $e")
    finally
      try Files.deleteIfExists(errFile)
      catch case NonFatal(_) => ()

  /** Copies at most `max` bytes; false when the stream had more. */
  private def copyBounded(in: InputStream, out: ByteArrayOutputStream, max: Int): Boolean =
    val buf = new Array[Byte](8192)
    var total = 0L
    var n = in.read(buf)
    while n >= 0 do
      total += n
      if total <= max then out.write(buf, 0, n)
      n = in.read(buf)
    total <= max

object GitCommand:
  /** Global option on every call: replacement objects (`refs/replace`) are never honoured. */
  val NoReplaceObjects = "--no-replace-objects"

/** [[GitProbe]] that runs the `git` executable READ-ONLY ([[GitCommand]]: inherited `GIT_*`
  * removed, `--no-replace-objects` on every call, bounded by `timeoutSeconds` and
  * `maxOutputBytes`):
  *   - `git -C REPO rev-parse --show-toplevel` must name REPO itself (the probe covers the whole
  *     work tree, not a nested or parent repository);
  *   - `git -C REPO rev-parse --verify HEAD` (40 hex; an unborn HEAD is refused);
  *   - `git --no-optional-locks -c core.fsmonitor=false -c core.untrackedCache=false -C REPO status
  *     --porcelain=v1 -z --untracked-files=all` (`--no-optional-locks`: status does not refresh or
  *     write the index; no file-system monitor or untracked cache is trusted);
  *   - `git --no-optional-locks -c core.fsmonitor=false -C REPO ls-files -v -z`: index entries
  *     flagged assume-unchanged or skip-worktree, which status hides ([[LsFilesV]]). The flags are
  *     only read; nothing here runs update-index or writes the index.
  * Any failure is a refusal (Left). Status may still execute clean/process filter commands that the
  * probed repository configures (git has no option that disables every filter driver); this is a
  * documented limit (JOBS.md).
  */
final class ProcessGitProbe(
    git: String = "git",
    timeoutSeconds: Long = 30,
    maxOutputBytes: Int = 16 * 1024 * 1024
) extends GitProbe:
  private val cmd = GitCommand(git, timeoutSeconds, maxOutputBytes)

  def probe(repo: Path): Either[String, GitState] =
    val dir =
      try repo.toRealPath()
      catch case NonFatal(e) => return Left(s"repository $repo: $e")
    for
      top <- cmd.run(Vector("-C", dir.toString, "rev-parse", "--show-toplevel")).map(trim)
      _ <- realPath(top).flatMap(t =>
        if t == dir then Right(()) else Left(s"$dir is not the top of its work tree ($t is)")
      )
      head <- cmd.run(Vector("-C", dir.toString, "rev-parse", "--verify", "HEAD")).map(trim)
      _ <-
        if CodeProvenance.Sha40.matches(head) then Right(())
        else Left(s"HEAD '$head' is not 40 hex")
      status <- cmd.run(
        Vector(
          "--no-optional-locks",
          "-c",
          "core.fsmonitor=false",
          "-c",
          "core.untrackedCache=false",
          "-C",
          dir.toString,
          "status",
          "--porcelain=v1",
          "-z",
          "--untracked-files=all"
        )
      )
      n <- PorcelainZ.entries(status)
      index <- cmd.run(
        Vector(
          "--no-optional-locks",
          "-c",
          "core.fsmonitor=false",
          "-C",
          dir.toString,
          "ls-files",
          "-v",
          "-z"
        )
      )
      flagged <- LsFilesV.flagged(index)
    yield GitState(head, n, Hashing.sha256Hex(status), flagged.size, LsFilesV.digest(flagged))

  private def trim(b: Array[Byte]): String = new String(b, UTF_8).trim

  private def realPath(s: String): Either[String, Path] =
    try Right(Path.of(s).toRealPath())
    catch case NonFatal(e) => Left(s"work tree top '$s': $e")
