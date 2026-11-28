package scholarchain.hadoop

import java.io.PrintStream
import java.nio.file.{Files, Path}

import scala.util.control.NonFatal

import scholarchain.core.id.RunId
import scholarchain.hadoop.pipeline.*

/** Production entry point of the local Hadoop ingestion (LocalJobRunner, local file system).
  *
  * {{{
  * RunIngestion --config FILE --input-root DIR --out DIR --repo DIR
  *              [--allow-dirty-tree true|false] [--code-inventory-sha256 HEX64]
  *              [--ingest-run-id run-<uuid4>] [--derived-run-id run-<uuid4>]
  * }}}
  *   - `--config`: the run configuration ([[RunConfig]], `hadoop-run-config-v1`): settings, limits
  *     and the input file lists relative to the input root; its SHA-256 is recorded;
  *   - `--input-root`: directory every configured input path is relative to;
  *   - `--out`: output root (run directories `<out>/<snapshot>/<run-id>` are created, never
  *     overwritten);
  *   - `--repo`: the TOP of the git work tree the code claims to come from. The path is NOT proof:
  *     HEAD, the status and the hidden index flags are read by git itself (read-only,
  *     [[ProcessGitProbe]]), and the executing classes are checked against that HEAD
  *     ([[BuildRecordVerifier]]).
  *
  * Code provenance (manifest parameters `code.*`, [[CodeProvenance]]) records two separate facts:
  *   - repository state (`code.treeState` = `code.repositoryState`, `clean|dirty`): `dirty` on any
  *     modified, staged, deleted or untracked path AND on any assume-unchanged or skip-worktree
  *     index entry (which `git status` hides);
  *   - artifact verification (`code.artifactVerification`, `verified|failed|unavailable`, with
  *     `code.artifactReasons`): the executing core and hadoop class directories must equal, file
  *     for file, the build record `META-INF/scholarchain/build-provenance-hadoop.json` read from
  *     the executing hadoop class directory; the record must list no managed inputs; and its inputs
  *     must equal the git objects at HEAD and cover every HEAD file under its rules. A jar or
  *     assembly code source is `unavailable`. `code.artifactClassesSha256` is computed at run time
  *     from the executing class directories; `code.buildRecordSha256` digests the record.
  *
  * `code.provenance=verified-clean` only when the artifact is verified AND the tree is clean. Any
  * other run is refused (exit 3, nothing written) unless `--allow-dirty-tree true` AND
  * `--code-inventory-sha256` are given; it then runs with `code.provenance=unverified`, the
  * truthful states and reasons, the inventory digest labelled caller-supplied, and a
  * `code.revisionMeaning` stating that codeRevision does not identify the executed code.
  *
  * Everything is checked before anything is written: arguments, configuration, code identity and
  * (in LocalPipeline) every input file and the per-file and aggregate size limits. Exit codes: 0
  * success, 2 usage or configuration error, 3 code-identity refusal, 1 pipeline failure.
  */
object RunIngestion:
  final case class Args(
      config: Path,
      inputRoot: Path,
      out: Path,
      repo: Path,
      allowDirty: Boolean,
      inventorySha256: Option[String],
      ingestRunId: Option[RunId],
      derivedRunId: Option[RunId]
  )

  val Required: Vector[String] = Vector("--config", "--input-root", "--out", "--repo")
  val Optional: Vector[String] =
    Vector("--allow-dirty-tree", "--code-inventory-sha256", "--ingest-run-id", "--derived-run-id")

  val Usage: String =
    "usage: RunIngestion --config FILE --input-root DIR --out DIR --repo DIR " +
      "[--allow-dirty-tree true|false] [--code-inventory-sha256 HEX64] " +
      "[--ingest-run-id run-<uuid4>] [--derived-run-id run-<uuid4>]"

  def parseArgs(args: Vector[String]): Either[Vector[String], Args] =
    def loop(
        xs: List[String],
        acc: Map[String, String]
    ): Either[Vector[String], Map[String, String]] =
      xs match
        case Nil                                           => Right(acc)
        case k :: _ if !(Required ++ Optional).contains(k) =>
          Left(Vector(s"unknown argument '$k'"))
        case k :: _ if acc.contains(k) => Left(Vector(s"$k given twice"))
        case k :: v :: tail            => loop(tail, acc + (k -> v))
        case k :: Nil                  => Left(Vector(s"$k needs a value"))
    loop(args.toList, Map.empty).flatMap { o =>
      val errs = Vector.newBuilder[String]
      Required.filterNot(o.contains).foreach(k => errs += s"$k is required")
      val allow = o.get("--allow-dirty-tree") match
        case None          => Some(false)
        case Some("true")  => Some(true)
        case Some("false") => Some(false)
        case Some(_)       =>
          errs += "--allow-dirty-tree must be true or false"
          None
      val inv = o.get("--code-inventory-sha256").map(_.stripPrefix("sha256:"))
      if inv.exists(h => !CodeProvenance.Hex64.matches(h)) then
        errs += "--code-inventory-sha256 must be 64 lowercase hex (optionally sha256:-prefixed)"
      def runId(k: String): Option[RunId] = o.get(k).flatMap { v =>
        RunId.parse(v) match
          case Right(r) => Some(r)
          case Left(e)  =>
            errs += s"$k: $e"
            None
      }
      val ingest = runId("--ingest-run-id")
      val derived = runId("--derived-run-id")
      if ingest.isDefined && ingest == derived then errs += "the two run IDs must differ"
      val e = errs.result()
      if e.nonEmpty then Left(e)
      else
        def p(k: String) = Path.of(o(k)).toAbsolutePath.normalize
        Right(
          Args(
            p("--config"),
            p("--input-root"),
            p("--out"),
            p("--repo"),
            allow.getOrElse(false),
            inv,
            ingest,
            derived
          )
        )
    }

  /** A refusal before anything was written. */
  final case class Refusal(exitCode: Int, messages: Vector[String])

  /** Arguments -> a checked PipelineRequest (configuration, code identity, seeds). Writes nothing.
    */
  def prepare(
      args: Vector[String],
      probe: GitProbe,
      verifier: ArtifactVerifier,
      control: RunControl = RunControl()
  ): Either[Refusal, PipelineRequest] =
    for
      a <- parseArgs(args).left.map(e => Refusal(2, e :+ Usage))
      _ <-
        if Files.isDirectory(a.inputRoot) then Right(())
        else Left(Refusal(2, Vector(s"--input-root ${a.inputRoot} is not a directory")))
      rc <- RunConfig.load(a.config).left.map(e => Refusal(2, e))
      state <- probe.probe(a.repo).left.map(e => Refusal(3, Vector(s"code identity: $e")))
      artifact = verifier.verify(a.repo, state.head)
      code <- CodeProvenance
        .decide(state, artifact, a.allowDirty, a.inventorySha256)
        .left
        .map(e => Refusal(3, Vector(e)))
      seeds <- rc.seeds(a.inputRoot).left.map(e => Refusal(2, e))
    yield
      val ingest = a.ingestRunId.getOrElse(RunId.fresh())
      val derived = a.derivedRunId.getOrElse {
        var d = RunId.fresh()
        while d == ingest do d = RunId.fresh()
        d
      }
      PipelineRequest(
        rc.settings,
        seeds._1,
        seeds._2,
        a.out,
        ingest,
        derived,
        code.gitHead,
        control,
        Some(RunAttestation(code, rc.sha256))
      )

  /** Runs the entry point; returns the exit code. A summary JSON line goes to `out`. */
  def run(
      args: Vector[String],
      probe: GitProbe,
      verifier: ArtifactVerifier,
      out: PrintStream,
      err: PrintStream,
      control: RunControl = RunControl()
  ): Int =
    prepare(args, probe, verifier, control) match
      case Left(r) =>
        r.messages.foreach(m => err.println(s"RunIngestion: $m"))
        r.exitCode
      case Right(req) =>
        try
          val result = LocalPipeline.run(req)
          out.println(summary(req, result))
          0
        catch
          case NonFatal(e) =>
            err.println(s"RunIngestion: run failed: $e")
            1

  def summary(req: PipelineRequest, r: PipelineResult): String =
    val a = req.attestation
    val c = a.map(_.code)
    def str(f: CodeProvenance => String): ujson.Value = ujson.Str(c.fold("unrecorded")(f))
    val inventory = c.flatMap(_.inventorySha256)
    ujson.write(
      ujson.Obj(
        "ingestRunId" -> ujson.Str(r.ingest.layout.runId.value),
        "ingestRunDir" -> ujson.Str(r.ingest.layout.runRoot.toString),
        "derivedRunId" -> ujson.Str(r.derived.layout.runId.value),
        "derivedRunDir" -> ujson.Str(r.derived.layout.runRoot.toString),
        "codeRevision" -> ujson.Str(req.codeRevision),
        "provenance" -> str(_.provenance.label),
        "treeState" -> str(_.treeState.label),
        "repositoryState" -> str(_.treeState.label),
        "statusEntries" -> str(_.statusEntries.toString),
        "hiddenFlagEntries" -> str(_.hiddenFlagEntries.toString),
        "artifactVerification" -> str(_.artifact.status.label),
        "artifactReasons" ->
          ujson.Arr.from(c.toVector.flatMap(_.artifact.reasons).map(ujson.Str(_))),
        "artifactClassesSha256" -> str(_.artifact.classesSha256.getOrElse("none")),
        "buildRecordSha256" -> str(_.artifact.buildRecordSha256.getOrElse("none")),
        "codeInventorySha256" -> ujson.Str(inventory.getOrElse("none")),
        "codeInventoryAttestation" -> ujson.Str(inventory.fold("none")(_ => "caller-supplied")),
        "revisionMeaning" -> str(_.revisionMeaning),
        "runConfigSha256" -> ujson.Str(a.fold("none")(_.runConfigSha256))
      )
    )

  /** The verifier of the classes actually executing: the code sources of core's `RunId` object
    * (`RunId.getClass`; RunId is an opaque type) and of this entry point, with the build record
    * read from the hadoop class directory. No caller-supplied path is used.
    */
  def executingVerifier(): ArtifactVerifier =
    BuildRecordVerifier(ExecutingRoots.of(RunId.getClass, RunIngestion.getClass))

  def main(args: Array[String]): Unit =
    val code = run(args.toVector, ProcessGitProbe(), executingVerifier(), System.out, System.err)
    System.out.flush()
    System.err.flush()
    System.exit(code)
