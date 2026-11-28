package scholarchain.hadoop.pipeline

import java.nio.charset.{Charset, StandardCharsets}
import java.nio.file.{Files, Path, StandardOpenOption}
import java.time.Instant
import java.util.NoSuchElementException

import scala.jdk.CollectionConverters.*

import org.apache.hadoop.fs.{Path => HPath}
import org.apache.hadoop.mapreduce.{Counters => HCounters, Job}
import org.apache.hadoop.util.NativeCodeLoader

import scholarchain.core.enums.SourceType
import scholarchain.core.id.{CodePointOrder, Hashing, RunId}
import scholarchain.core.json.Wire
import scholarchain.core.provenance.{DatasetInput, RunManifest}
import scholarchain.hadoop.dblp.EntityTable
import scholarchain.hadoop.format.{BlockStats, ExactGroupStats, TaskStats}
import scholarchain.hadoop.io.{DblpProlog, PrologInfo}
import scholarchain.hadoop.jobs.{BlockingKeyJob, CandidateJoinJob, CandidateSignatureJob}
import scholarchain.hadoop.jobs.{CoauthorPairExpansionJob, DblpSparqlExtractJob, DblpXmlExtractJob}
import scholarchain.hadoop.jobs.{ExactIdentifierJob, MemberCoverageJob, PublicationTeamJob}
import scholarchain.hadoop.jobs.SourceNormalizeJob

/** The DBLP seed input of a run. Paths are absolute local files below `inputRoot`; reject and
  * manifest paths are recorded relative to `inputRoot`. The charset is explicit per input.
  */
sealed trait DblpSeed:
  def inputRoot: Path
  def snapshot: String
  def snapshotYear: Int
  def charset: Charset

/** The dblp XML seed: one or more XML files (each a complete document with its own prolog, all in
  * `charset` and all naming the same DOCTYPE system ID) and at most one pinned entity table that
  * applies to every file. Limits: no per-file envelope limit applies to XML (records are bounded by
  * `maxRecordBytes`, each prolog by `maxPrologBytes`, the entity table by `maxDtdBytes`); every XML
  * file and the entity table count toward the run total `maxInputBytes`. The file list is a set
  * (sorted by input-root-relative path by the run).
  */
final case class DblpXmlSeed(
    inputRoot: Path,
    files: Vector[Path],
    snapshot: String,
    snapshotYear: Int,
    charset: Charset,
    entityTable: Option[(Path, String)]
) extends DblpSeed

object DblpXmlSeed:
  /** The single-file form. */
  def apply(
      inputRoot: Path,
      file: Path,
      snapshot: String,
      snapshotYear: Int,
      charset: Charset,
      entityTable: Option[(Path, String)]
  ): DblpXmlSeed =
    DblpXmlSeed(inputRoot, Vector(file), snapshot, snapshotYear, charset, entityTable)

/** The dblp SPARQL seed: one or more works files and one or more authorships files (each a SPARQL
  * results JSON document, each at most `maxEnvelopeBytes`; the run total, over every input file of
  * every role, at most `maxInputBytes`). The works and authorships of all files are joined on the
  * dblp key, so a key may appear in any file; identical repeats are counted as DUPLICATE and
  * differing ones are rejected, exactly as within one file. The file lists are sets: the run sorts
  * them by input-root-relative path, so the output does not depend on the order given.
  */
final case class DblpSparqlSeed(
    inputRoot: Path,
    worksFiles: Vector[Path],
    authorshipsFiles: Vector[Path],
    snapshot: String,
    snapshotYear: Int
) extends DblpSeed:
  def charset: Charset = StandardCharsets.UTF_8

object DblpSparqlSeed:
  /** The single-file form (one works file, one authorships file). */
  def apply(
      inputRoot: Path,
      works: Path,
      authorships: Path,
      snapshot: String,
      snapshotYear: Int
  ): DblpSparqlSeed =
    DblpSparqlSeed(inputRoot, Vector(works), Vector(authorships), snapshot, snapshotYear)

/** The files of one enrichment source role (each a UTF-8 JSON envelope of at most
  * `maxEnvelopeBytes`) and their common snapshot label. The list is a set (sorted by the run).
  */
final case class SourceRole(files: Vector[Path], snapshot: String)

/** Optional enrichment inputs (UTF-8 JSON envelopes below `inputRoot`), per source one
  * [[SourceRole]] with one or more files.
  */
final case class SourceSeed(
    inputRoot: Path,
    openalexRole: Option[SourceRole],
    crossrefRole: Option[SourceRole],
    orcidRole: Option[SourceRole]
):
  def roles: Vector[(SourceType, SourceRole)] =
    Vector(
      openalexRole.map(SourceType.OPENALEX -> _),
      crossrefRole.map(SourceType.CROSSREF -> _),
      orcidRole.map(SourceType.ORCID -> _)
    ).flatten

  def files: Vector[(SourceType, Path, String)] =
    roles.flatMap((t, r) => r.files.map(p => (t, p, r.snapshot)))

object SourceSeed:
  /** The single-file form: at most one file per source. */
  @scala.annotation.targetName("singleFile")
  def apply(
      inputRoot: Path,
      openalex: Option[(Path, String)] = None,
      crossref: Option[(Path, String)] = None,
      orcid: Option[(Path, String)] = None
  ): SourceSeed =
    def role(o: Option[(Path, String)]) = o.map((p, s) => SourceRole(Vector(p), s))
    SourceSeed(inputRoot, role(openalex), role(crossref), role(orcid))

/** One pipeline execution: an ingestion run (`ingestRunId`) and a derived run (`derivedRunId`)
  * whose records name the ingestion run in `provenance.inputRunIds`. `control` carries the
  * run-level deadline and cancellation (default: none; the per-job timeout still applies).
  */
final case class PipelineRequest(
    settings: PipelineSettings,
    seed: DblpSeed,
    sources: Option[SourceSeed],
    outputRoot: Path,
    ingestRunId: RunId,
    derivedRunId: RunId,
    codeRevision: String,
    control: RunControl = RunControl(),
    attestation: Option[RunAttestation] = None
)

object PipelineRequest:
  /** The wave-1 form: DBLP seed only, with a fresh run ID for the derived run. */
  def apply(
      settings: PipelineSettings,
      seed: DblpSeed,
      outputRoot: Path,
      runId: RunId,
      codeRevision: String
  ): PipelineRequest =
    PipelineRequest(settings, seed, None, outputRoot, runId, RunId.fresh(), codeRevision)

/** Counters of one finished job: group -> name -> value (sorted). */
final case class JobOutcome(job: PipelineJob, counters: Map[String, Map[String, Long]]):
  def get(group: String, name: String): Long =
    counters.get(group).flatMap(_.get(name)).getOrElse(0L)
  def count(name: CounterName): Long = get(Counters.group(job), name.toString)
  def countName(name: String): Long = get(Counters.group(job), name)
  def rejectCount(code: String): Long = get(Counters.rejectGroup(job), code)
  def annotateCount(code: String): Long = get(Counters.annotateGroup(job), code)

final case class DatasetSummary(
    job: PipelineJob,
    dataset: Dataset,
    path: Path,
    files: Vector[String],
    records: Long
)

/** The outcome of one run (ingestion or derived). */
final case class RunResult(
    layout: OutputLayout,
    parentRunIds: Vector[RunId],
    jobs: Vector[JobOutcome],
    datasets: Vector[DatasetSummary],
    taskStats: TaskStats,
    blockStats: BlockStats,
    prolog: Option[PrologInfo],
    groupStats: ExactGroupStats = ExactGroupStats.Zero
)

final case class PipelineResult(ingest: RunResult, derived: RunResult):
  def layout: OutputLayout = ingest.layout
  def stats: TaskStats = ingest.taskStats
  def blockStats: BlockStats = derived.blockStats
  def groupStats: ExactGroupStats = derived.groupStats
  def prolog: Option[PrologInfo] = ingest.prolog

  def run(j: PipelineJob): RunResult = if j.ingestion then ingest else derived

  def job(j: PipelineJob): JobOutcome =
    run(j).jobs
      .find(_.job == j)
      .getOrElse(throw new NoSuchElementException(s"job ${j.dirName} did not run"))

  def dataset(j: PipelineJob, d: Dataset): DatasetSummary =
    run(j).datasets
      .find(s => s.job == j && s.dataset == d)
      .getOrElse(throw new NoSuchElementException(s"no dataset ${j.dirName}/${d.dirName}"))

  def datasetDir(j: PipelineJob, d: Dataset): Path = run(j).layout.datasetDir(j, d)

final class PipelineException(msg: String) extends RuntimeException(msg)
final class RunDirectoryExists(path: Path)
    extends RuntimeException(s"run directory already exists: $path")

/** A job completed unsuccessfully or passed `limits.jobTimeoutSeconds`. Thrown by LocalPipeline
  * only after cleanup confirmed termination, with `stop` holding that evidence; an unconfirmed
  * cleanup throws [[TerminationUnconfirmed]] instead (with the original failure in its evidence).
  */
final class JobFailed(
    val job: PipelineJob,
    val detail: String,
    val counters: Map[String, Map[String, Long]],
    val stop: Option[StopEvidence] = None
) extends RuntimeException(s"job ${job.dirName} failed: $detail")

/** Runs the Phase 4 chain locally. Every job is a real MapReduce job on LocalJobRunner and the
  * local file system.
  *
  * Ingestion run: DBLP extract (XML or SPARQL) -> source normalize (when sources are given) ->
  * publication teams -> pair expansion. Derived run (parent: the ingestion run): exact identifier
  * groups, candidate signatures, blocking passes for levels 1, 2 and 3, candidate join, member
  * coverage.
  */
object LocalPipeline:
  val IngestStep = "hadoop.ingest"
  val DerivedStep = "hadoop.derive"

  /** Hadoop TaskCounter/JobCounter names kept in the report (run-independent ones only). */
  val FrameworkCounters: Set[String] = Set(
    "MAP_INPUT_RECORDS",
    "MAP_OUTPUT_RECORDS",
    "REDUCE_INPUT_GROUPS",
    "REDUCE_INPUT_RECORDS",
    "REDUCE_OUTPUT_RECORDS",
    "COMBINE_INPUT_RECORDS"
  )

  final case class InputFile(
      relPath: String,
      bytes: Long,
      sha256: String,
      role: String,
      sourceType: SourceType,
      snapshot: String,
      charset: Charset
  )

  /** The process-wide quarantine: tripped by a [[TerminationUnconfirmed]] stop. */
  private val processQuarantine = new Quarantine

  /** Preallocated quarantine reason for an uncertain run (tripped before any other allocation). */
  private val UncertainReason: String =
    "termination uncertain: an error escaped the cleanup while a job submission was in doubt"

  /** At most one pipeline runs per JVM: a second concurrent run is refused, never queued; the
    * permit is never given back while earlier work may still be running.
    */
  private val processGate = new RunGate(processQuarantine)

  /** Why this JVM refuses pipeline runs (None: it does not). */
  def quarantined: Option[String] = processQuarantine.reason

  /** Quarantines this JVM (fail-closed; irreversible for the process). */
  def quarantine(reason: String): Unit = processQuarantine.trip(reason)

  /** The jobs a request runs, in order. */
  def plan(req: PipelineRequest): Vector[PipelineJob] =
    val extract = req.seed match
      case _: DblpXmlSeed    => PipelineJob.DblpXmlExtract
      case _: DblpSparqlSeed => PipelineJob.DblpSparqlExtract
    val normalize =
      Option.when(req.sources.exists(_.files.nonEmpty))(PipelineJob.SourceNormalize).toVector
    Vector(extract) ++ normalize ++
      Vector(
        PipelineJob.PublicationTeam,
        PipelineJob.CoauthorPairExpansion,
        PipelineJob.ExactIdentifier,
        PipelineJob.CandidateSignature
      ) ++ PipelineJob.BlockingLevels ++
      Vector(PipelineJob.CandidateJoin, PipelineJob.MemberCoverage)

  /** The jobs of one execution: what was launched and completed, and how a stop is handled. */
  private final class Ctx(
      val control: RunControl,
      val plan: Vector[PipelineJob],
      val q: Quarantine
  ):
    private val launchedB = Vector.newBuilder[PipelineJob]
    private val completedB = Vector.newBuilder[PipelineJob]
    def launch(j: PipelineJob): Unit = launchedB += j
    def complete(j: PipelineJob): Unit = completedB += j
    def launched: Vector[PipelineJob] = launchedB.result()
    def completed: Vector[PipelineJob] = completedB.result()

    /** The job whose submission may have begun and whose termination is not yet positively
      * established (no `isComplete == true` observed, or cleanup not confirmed). Set before submit
      * is attempted; cleared only by a true completion observation or a confirmed cleanup. While
      * set, an escaping error is never settled from a thread scan ([[uncertain]]).
      */
    @volatile var inDoubt: Option[PipelineJob] = None

    /** Throws when the run must stop before anything more is started. */
    def checkStop(): Unit = control.stopCause.foreach((c, d) => abort(c, d, None, None))

    /** The cleanup of every exit after submission may have begun: kills the active job if it may
      * still be running (completion false or unknown), then re-polls within `terminationWait`.
      *
      * Decision rule: with an active job (whose submission may have begun), termination is
      * CONFIRMED only when an `isComplete` call has RETURNED true AND, at a poll at or after that,
      * no LocalJobRunner thread is alive. A throwing or interrupted `isComplete` is unknown and is
      * re-polled; a throwing `submit` or `kill` and an empty thread scan are never evidence. If no
      * successful `true` is observed before the deadline, termination is UNCONFIRMED. Without an
      * active job (a stop between jobs, or a later step), confirmation needs no LocalJobRunner
      * thread alive. Then it throws:
      *   - unconfirmed: trips the quarantine (the gate then keeps its permit) and throws
      *     [[TerminationUnconfirmed]];
      *   - confirmed: DeadlineExceeded / PipelineCancelled / JobFailed (timeout, unsuccessful job)
      *     / PipelineAborted (an exception).
      *
      * The original failure is kept (`originalFailure`, and as the cause where it is not the thrown
      * exception itself); cleanup exceptions are recorded and added as suppressed, never replacing
      * it. A pending interrupt is cleared for the bounded wait and restored afterwards; an
      * interrupt during the wait ends it unconfirmed.
      */
    def abort(
        cause: StopCause,
        detail: String,
        active: Option[(PipelineJob, JobHandle)],
        original: Option[Throwable],
        counters: Map[String, Map[String, Long]] = Map.empty
    ): Nothing =
      val wasInterrupted =
        Thread.currentThread.isInterrupted || original.exists(_.isInstanceOf[InterruptedException])
      val outcome =
        try outcomeOf(cause, detail, active, original, counters)
        catch case t: Throwable => escaped(cause, detail, active, original, t, wasInterrupted)
      throw outcome

    /** The body of [[abort]]: returns the exception to throw. */
    private def outcomeOf(
        cause: StopCause,
        detail: String,
        active: Option[(PipelineJob, JobHandle)],
        original: Option[Throwable],
        counters: Map[String, Map[String, Long]]
    ): Throwable =
      val detected = System.nanoTime()
      // a pending interrupt is cleared so the bounded wait can run, and restored afterwards
      val restoreInterrupt =
        Thread.interrupted() || original.exists(_.isInstanceOf[InterruptedException])
      val cleanup = scala.collection.mutable.ArrayBuffer.empty[Throwable]
      var suppressedCount = 0
      def record(e: Throwable): Unit =
        if cleanup.size < 10 then cleanup += e else suppressedCount += 1
      def guard[A](fallback: => A)(f: => A): A =
        try f
        catch
          case e: InterruptedException =>
            record(e)
            Thread.currentThread.interrupt() // ends the wait below, unconfirmed
            fallback
          case scala.util.control.NonFatal(e) =>
            record(e)
            fallback
      // Completion evidence. Only an `isComplete` call that RETURNS true is positive evidence; a
      // call that throws (or is interrupted) is UNKNOWN and never counts as complete. Job
      // completion is terminal in Hadoop (SUCCEEDED / FAILED / KILLED never revert), so one
      // successful `true` observation stays valid for the rest of the cleanup.
      var lastComplete: Option[Boolean] = None
      var seenComplete = false
      def observe(h: JobHandle): Option[Boolean] =
        guard[Option[Boolean]](None) {
          val c = h.isComplete
          lastComplete = Some(c)
          if c then seenComplete = true
          Some(c)
        }
      def complete(h: JobHandle): Boolean =
        seenComplete || observe(h).contains(true) // unknown (None) is NOT complete
      // unknown completion: the job may still be running, so it is killed
      val mayRun = active.exists((_, h) => !observe(h).contains(true))
      val kill = active.filter(_ => mayRun).map { (_, h) =>
        guard[Either[String, Unit]](Left(s"kill failed: ${cleanup.lastOption.getOrElse("")}")) {
          h.kill()
          Right(())
        }
      }
      val killError = kill
        .flatMap(_.left.toOption)
        .map(_ => s"kill failed: ${cleanup.lastOption.fold("?")(_.toString)}")
      val threads = () =>
        guard(Vector("thread evidence unavailable"))(Termination.localRunnerThreads())
      // an interrupt raised during the kill or the wait ends the wait: confirmed only if the
      // evidence already holds
      val obs = Termination.await(
        () => active.forall((_, h) => complete(h)),
        threads,
        control.terminationWait,
        control.pollMillis
      )
      // any interrupt seen before or during the cleanup stays visible to the caller
      if restoreInterrupt || Thread.currentThread.isInterrupted then
        Thread.currentThread.interrupt()
      val l = launched
      val errors = cleanup.toVector
      val more =
        if suppressedCount > 0 then Vector(s"... $suppressedCount more cleanup errors")
        else Vector()
      val ev = StopEvidence(
        cause = cause,
        detail = detail,
        plan = plan,
        launched = l,
        completed = completed,
        stopped = active.map(_._1),
        notStarted = plan.filterNot(l.contains),
        killRequested = kill.exists(_.isRight),
        killError = killError,
        jobReportedComplete = active.flatMap(_ => lastComplete),
        liveRunnerThreads = obs.live,
        terminationConfirmed = obs.confirmed,
        stopDetectedNanos = detected,
        terminationConfirmedNanos = obs.confirmedAtNanos,
        originalFailure = original,
        cleanupErrors = errors.map(_.toString) ++ more
      )
      val thrown: Throwable =
        if !ev.terminationConfirmed then
          q.trip(ev.summary)
          TerminationUnconfirmed(ev)
        else
          cause match
            case StopCause.Deadline                               => DeadlineExceeded(ev)
            case StopCause.Cancelled                              => PipelineCancelled(ev)
            case StopCause.Error                                  => PipelineAborted(ev)
            case StopCause.JobTimeout | StopCause.JobUnsuccessful =>
              val j = active.map(_._1).getOrElse(fail(s"$cause without an active job"))
              JobFailed(j, detail, counters, Some(ev))
      original.foreach { o =>
        if thrown.getCause == null then thrown.initCause(o)
        errors.foreach(e => if e ne o then o.addSuppressed(e))
      }
      errors.foreach(thrown.addSuppressed)
      if ev.terminationConfirmed then inDoubt = None // positively established
      thrown

    /** A failure that escaped the cleanup itself (`guard` handles only non-fatal errors and
      * interrupts, so this is a fatal error such as LinkageError, or a defect). Nothing about the
      * job's termination was established: the run is UNCERTAIN. The gate's quarantine is tripped
      * (so the permit is kept) and no thread scan is consulted. The result:
      *   - a fatal `t` is RETHROWN unchanged (a fatal error is never converted or swallowed, and no
      *     recovery is claimed); the original failure and a [[TerminationUnconfirmed]] carrying the
      *     evidence are attached to it as suppressed exceptions;
      *   - a non-fatal `t` gives a [[TerminationUnconfirmed]] with cause = the original failure (if
      *     any) and `t` as suppressed.
      */
    private def escaped(
        cause: StopCause,
        detail: String,
        active: Option[(PipelineJob, JobHandle)],
        original: Option[Throwable],
        t: Throwable,
        wasInterrupted: Boolean
    ): Throwable =
      // FIRST, before any allocation: a preallocated constant reason (even if building the
      // evidence below fails, the gate is already quarantined)
      q.trip(UncertainReason)
      val l = launched
      val ev = StopEvidence(
        cause = cause,
        detail = s"$detail; cleanup failed: $t",
        plan = plan,
        launched = l,
        completed = completed,
        stopped = active.map(_._1).orElse(inDoubt),
        notStarted = plan.filterNot(l.contains),
        killRequested = false,
        killError = None,
        jobReportedComplete = None,
        liveRunnerThreads = Vector(s"unknown: cleanup failed with $t"),
        terminationConfirmed = false,
        stopDetectedNanos = System.nanoTime(),
        terminationConfirmedNanos = None,
        originalFailure = original,
        cleanupErrors = Vector(t.toString)
      )
      val unconfirmed = TerminationUnconfirmed(ev)
      original.foreach(o => if o ne t then unconfirmed.initCause(o))
      if wasInterrupted then Thread.currentThread.interrupt()
      if scala.util.control.NonFatal(t) then
        unconfirmed.addSuppressed(t)
        unconfirmed
      else
        original.foreach(o => if o ne t then t.addSuppressed(o))
        t.addSuppressed(unconfirmed)
        t

    /** An error reached the run's outer handler while a job's submission was still in doubt (its
      * completion never observed true): never settled from a thread scan.
      */
    def uncertain(e: Throwable): Throwable =
      val already = q.reason.isDefined // quarantined by the cleanup that raised it
      q.trip(UncertainReason) // first, before any allocation (no-op if already tripped)
      if already then e
      else escaped(StopCause.Error, "error while a submission was in doubt", None, None, e, false)

    /** The end of a run that launched jobs and ended without a stop: no LocalJobRunner thread may
      * outlive it (bounded wait), otherwise quarantine.
      */
    def settle(original: Option[Throwable]): Unit =
      if launched.nonEmpty then
        original match
          case Some(e) => abort(StopCause.Error, s"run ended with $e", None, Some(e))
          case None    =>
            val obs = Termination.await(
              () => true,
              () => Termination.localRunnerThreads(),
              control.terminationWait,
              control.pollMillis
            )
            if !obs.confirmed then
              abort(StopCause.Error, "LocalJobRunner threads outlived a completed run", None, None)

  /** Runs one request. Refused immediately when the JVM is quarantined or another run is active.
    * The request's [[RunControl]] is checked before anything is written, before each run directory
    * is created and before each job; the active job is monitored and killed on a stop, and every
    * exit after a submission goes through the bounded cleanup (`Ctx.abort` / `settle`).
    */
  def run(req: PipelineRequest): PipelineResult = runIn(req, processGate)

  /** [[run]] on a given gate (tests use their own instance). The permit is given back only if the
    * gate's quarantine is untripped, i.e. after confirmed termination of everything started.
    */
  private[pipeline] def runIn(req: PipelineRequest, gate: RunGate): PipelineResult =
    gate.quarantine.check()
    if !gate.tryEnter() then fail("another LocalPipeline run is active in this JVM")
    var ctxRef: Ctx = null
    try
      gate.quarantine.check()
      val ctx = Ctx(req.control, plan(req), gate.quarantine)
      ctxRef = ctx
      val result =
        try runLocked(req, ctx)
        catch
          case e: PipelineStopped               => throw e // cleanup done
          case e: JobFailed if e.stop.isDefined => throw e // cleanup done
          case e: Throwable                     =>
            // a submission still in doubt is never settled from a thread scan
            if ctx.inDoubt.isDefined then throw ctx.uncertain(e)
            ctx.settle(Some(e)) // throws after cleanup when jobs were launched
            throw e
      ctx.settle(None)
      result
    finally
      // an in-doubt run never gives the permit back, even if tripping the quarantine failed
      val inDoubt = ctxRef != null && ctxRef.inDoubt.isDefined
      if gate.quarantine.reason.isEmpty && !inDoubt then gate.leave()

  private def runLocked(req: PipelineRequest, ctx: Ctx): PipelineResult =
    val settings = PipelineSettings.check(req.settings).fold(p => fail(p.mkString("; ")), identity)
    if req.control.problems.nonEmpty then fail(req.control.problems.mkString("; "))
    val seed = req.seed
    OutputLayout.checkSnapshot(seed.snapshot).fold(fail, identity)
    req.sources.toVector
      .flatMap(_.files)
      .foreach((_, _, s) => OutputLayout.checkSnapshot(s).fold(fail, identity))
    if !DblpProlog.SupportedCharsets.contains(seed.charset) then
      fail(s"charset ${seed.charset.name} is not supported")
    if !"[0-9a-f]{40}".r.matches(req.codeRevision) then
      fail("codeRevision must be a 40-hex git SHA")
    if req.ingestRunId == req.derivedRunId then fail("the derived run needs its own run ID")
    req.attestation.foreach { a =>
      a.problems.foreach(fail)
      if a.code.gitHead != req.codeRevision then
        fail(
          s"codeRevision ${req.codeRevision} differs from the attested git HEAD ${a.code.gitHead}"
        )
    }
    val inputs = checkInputs(settings, req)
    // every prolog is verified before anything is written (a refused input leaves no run
    // directory). Several XML files must agree on the declared encoding, DOCTYPE system ID and
    // byte order mark (one entity table and one charset serve them all); the run report records
    // the prolog of the first file in canonical order (its endOffset is that file's).
    val prolog = seed match
      case x: DblpXmlSeed =>
        val infos = canonical(x.inputRoot, x.files).map { f =>
          val in = Files.newInputStream(f)
          try
            DblpProlog
              .read(in, settings.limits.maxPrologBytes, x.charset)
              .fold(e => fail(s"$f: $e"), identity)
          finally in.close()
        }
        val shapes = infos.map(p => (p.declaredEncoding, p.doctypeSystemId, p.byteOrderMark))
        if shapes.distinct.size > 1 then
          fail(
            "dblp-xml files disagree on declared encoding / DOCTYPE system ID / byte order mark: " +
              shapes.distinct.mkString(", ")
          )
        infos.headOption
      case _: DblpSparqlSeed => None
    val root = req.outputRoot.toAbsolutePath.normalize
    val ingest = OutputLayout(root, seed.snapshot, req.ingestRunId)
    val derived = OutputLayout(root, seed.snapshot, req.derivedRunId)
    Vector(ingest, derived).foreach(l =>
      if Files.exists(l.runRoot) then throw RunDirectoryExists(l.runRoot)
    )
    val a = ingestion(ctx, req, settings, inputs, prolog, ingest)
    val b = derivation(ctx, req, settings, a, derived)
    PipelineResult(a, b)

  private def h(p: Path): HPath = new HPath(p.toAbsolutePath.normalize.toUri)

  private def create(layout: OutputLayout, manifest: String): Unit =
    Files.createDirectories(layout.runRoot.getParent)
    Files.createDirectory(layout.runRoot) // fails if a concurrent run created it
    writeCreateOnly(layout.manifestFile, manifest)

  private def ingestion(
      ctx: Ctx,
      req: PipelineRequest,
      settings: PipelineSettings,
      inputs: Vector[InputFile],
      prolog: Option[PrologInfo],
      layout: OutputLayout
  ): RunResult =
    val seed = req.seed
    ctx.checkStop() // a stopped request writes no run directory
    create(layout, manifestLine(req, settings, layout.runId, IngestStep, inputs, Vector.empty))
    val base = LocalJobConf.create(layout.scratchDir, settings.limits)
    val extract = seed match
      case _: DblpXmlSeed    => PipelineJob.DblpXmlExtract
      case _: DblpSparqlSeed => PipelineJob.DblpSparqlExtract
    val reducers = settings.limits.reducers
    val seedConf =
      taskConf(req, settings, layout.runId, seed.inputRoot, Vector.empty, Some(seed.charset))
    val o1 = runJob(ctx, layout, settings, base, extract, seedConf) { job =>
      seed match
        case x: DblpXmlSeed =>
          DblpXmlExtractJob.configure(
            job,
            canonical(x.inputRoot, x.files).map(h),
            h(layout.jobDir(extract)),
            reducers
          )
        case s: DblpSparqlSeed =>
          DblpSparqlExtractJob.configure(
            job,
            canonical(s.inputRoot, s.worksFiles).map(h),
            canonical(s.inputRoot, s.authorshipsFiles).map(h),
            h(layout.jobDir(extract)),
            reducers
          )
    }
    val o2 = req.sources.filter(_.files.nonEmpty).map { src =>
      val conf = taskConf(
        req,
        settings,
        layout.runId,
        src.inputRoot,
        Vector.empty,
        Some(StandardCharsets.UTF_8)
      )
      runJob(ctx, layout, settings, base, PipelineJob.SourceNormalize, conf) { job =>
        SourceNormalizeJob.configure(
          job,
          src.roles.flatMap((t, r) =>
            canonical(src.inputRoot, r.files).map(p => SourceNormalizeJob.SourceFile(t, h(p)))
          ),
          h(layout.jobDir(PipelineJob.SourceNormalize)),
          reducers
        )
      }
    }
    // curated inputs of later jobs are core JSON lines, always UTF-8
    val runConf =
      taskConf(
        req,
        settings,
        layout.runId,
        layout.runRoot,
        Vector.empty,
        Some(StandardCharsets.UTF_8)
      )
    val o3 = runJob(ctx, layout, settings, base, PipelineJob.PublicationTeam, runConf) { job =>
      PublicationTeamJob.configure(
        job,
        h(layout.datasetDir(extract, Dataset.Work)),
        h(layout.jobDir(PipelineJob.PublicationTeam)),
        reducers
      )
    }
    val o4 = runJob(ctx, layout, settings, base, PipelineJob.CoauthorPairExpansion, runConf) {
      job =>
        CoauthorPairExpansionJob.configure(
          job,
          h(layout.datasetDir(PipelineJob.PublicationTeam, Dataset.Team)),
          h(layout.jobDir(PipelineJob.CoauthorPairExpansion)),
          reducers
        )
    }
    finish(
      req,
      settings,
      layout,
      Vector.empty,
      Vector(Some(o1), o2, Some(o3), Some(o4)).flatten,
      inputs,
      prolog
    )

  private def derivation(
      ctx: Ctx,
      req: PipelineRequest,
      settings: PipelineSettings,
      ingest: RunResult,
      layout: OutputLayout
  ): RunResult =
    val parents = Vector(ingest.layout.runId)
    ctx.checkStop() // no derived run directory after a stop
    create(layout, manifestLine(req, settings, layout.runId, DerivedStep, Vector.empty, parents))
    val base = LocalJobConf.create(layout.scratchDir, settings.limits)
    val reducers = settings.limits.reducers
    val utf8 = Some(StandardCharsets.UTF_8)
    val fromIngest = taskConf(req, settings, layout.runId, ingest.layout.runRoot, parents, utf8)
    val fromDerived = taskConf(req, settings, layout.runId, layout.runRoot, parents, utf8)
    val extract = ingest.jobs
      .map(_.job)
      .find(j => j == PipelineJob.DblpXmlExtract || j == PipelineJob.DblpSparqlExtract)
      .getOrElse(fail("no DBLP extract job ran"))
    val sourced = ingest.jobs.exists(_.job == PipelineJob.SourceNormalize)
    def in(j: PipelineJob, d: Dataset): HPath = h(ingest.layout.datasetDir(j, d))
    def mine(j: PipelineJob, d: Dataset): HPath = h(layout.datasetDir(j, d))
    val sourceInputs =
      if sourced then
        Vector(
          in(PipelineJob.SourceNormalize, Dataset.SourceWork),
          in(PipelineJob.SourceNormalize, Dataset.SourcePerson)
        )
      else Vector.empty
    val o1 = runJob(ctx, layout, settings, base, PipelineJob.ExactIdentifier, fromIngest) { job =>
      ExactIdentifierJob.configure(
        job,
        in(extract, Dataset.Work) +: sourceInputs,
        h(layout.jobDir(PipelineJob.ExactIdentifier)),
        reducers
      )
    }
    val o2 = runJob(ctx, layout, settings, base, PipelineJob.CandidateSignature, fromIngest) {
      job =>
        CandidateSignatureJob.configure(
          job,
          Vector(in(extract, Dataset.Work), in(extract, Dataset.DblpMetadata)) ++ sourceInputs,
          h(layout.jobDir(PipelineJob.CandidateSignature)),
          reducers
        )
    }
    val passes = (1 to 3).toVector.map { level =>
      val pj = PipelineJob.blocking(level)
      val inputs =
        if level == 1 then Vector(mine(PipelineJob.CandidateSignature, Dataset.Signature))
        else (1 until level).toVector.map(l => mine(PipelineJob.blocking(l), Dataset.Fallback))
      runJob(ctx, layout, settings, base, pj, fromDerived) { job =>
        BlockingKeyJob.configure(job, level, inputs, h(layout.jobDir(pj)), reducers)
      }
    }
    val o6 = runJob(ctx, layout, settings, base, PipelineJob.CandidateJoin, fromDerived) { job =>
      CandidateJoinJob.configure(
        job,
        PipelineJob.BlockingLevels.map(mine(_, Dataset.Occurrence)),
        h(layout.jobDir(PipelineJob.CandidateJoin)),
        reducers
      )
    }
    val o7 = runJob(ctx, layout, settings, base, PipelineJob.MemberCoverage, fromDerived) { job =>
      MemberCoverageJob.configure(
        job,
        Vector(
          mine(PipelineJob.CandidateSignature, Dataset.Signature),
          mine(PipelineJob.CandidateJoin, Dataset.Candidate)
        ),
        h(layout.jobDir(PipelineJob.MemberCoverage)),
        reducers
      )
    }
    finish(
      req,
      settings,
      layout,
      parents,
      Vector(o1, o2) ++ passes ++ Vector(o6, o7),
      Vector.empty,
      None
    )

  private def finish(
      req: PipelineRequest,
      settings: PipelineSettings,
      layout: OutputLayout,
      parents: Vector[RunId],
      outcomes: Vector[JobOutcome],
      inputs: Vector[InputFile],
      prolog: Option[PrologInfo]
  ): RunResult =
    val datasets = outcomes.flatMap(o => Dataset.of(o.job).map(d => summarize(layout, o.job, d)))
    val taskStats = outcomes
      .filter(_.job == PipelineJob.CoauthorPairExpansion)
      .flatMap(o => partFiles(layout.datasetDir(o.job, Dataset.Stats)))
      .flatMap(lines)
      .map(l => Wire.decode[TaskStats](l).fold(f => fail(s"task stats: ${f.mkString}"), identity))
      .foldLeft(TaskStats.Zero)(TaskStats.merge)
    val blockStats = outcomes
      .filter(o => PipelineJob.BlockingLevels.contains(o.job))
      .flatMap(o => partFiles(layout.datasetDir(o.job, Dataset.BlockStatsData)))
      .flatMap(lines)
      .map(l => Wire.decode[BlockStats](l).fold(f => fail(s"block stats: ${f.mkString}"), identity))
      .foldLeft(BlockStats.Zero)(BlockStats.merge)
    val groupStats = outcomes
      .filter(_.job == PipelineJob.ExactIdentifier)
      .flatMap(o => partFiles(layout.datasetDir(o.job, Dataset.ExactGroupStatsData)))
      .flatMap(lines)
      .map(l =>
        Wire.decode[ExactGroupStats](l).fold(f => fail(s"group stats: ${f.mkString}"), identity)
      )
      .foldLeft(ExactGroupStats.Zero)(ExactGroupStats.merge)
    val result =
      RunResult(layout, parents, outcomes, datasets, taskStats, blockStats, prolog, groupStats)
    writeCreateOnly(layout.reportFile, RunReport.render(req, settings, inputs, result))
    writeCreateOnly(layout.exportIndexFile, RunReport.exportIndex(result))
    result

  private def fail(msg: String): Nothing = throw PipelineException(msg)

  private def relative(root: Path, p: Path): String =
    val r = root.toAbsolutePath.normalize
    val a = p.toAbsolutePath.normalize
    if !a.startsWith(r) then fail(s"input $a is not below the input root $r")
    r.relativize(a).toString.replace('\\', '/')

  /** The files of one role in canonical order: by input-root-relative path (code-point order). */
  private def canonical(root: Path, files: Vector[Path]): Vector[Path] =
    files.sortBy(p => relative(root, p))(using CodePointOrder.ordering)

  /** Verifies every input file of the request BEFORE anything is written (a refused input leaves no
    * run directory) and returns them in canonical order (role order, then relative path):
    *   - every role has at least one file; no file is named twice (in any role); every file is a
    *     regular, uncompressed file below its input root whose Hadoop path contains no `,` or `;`
    *     (MultipleInputs separators);
    *   - per file: SPARQL results and source envelopes at most `maxEnvelopeBytes`, the entity table
    *     at most `maxDtdBytes`;
    *   - over ALL files of the run (every role): the total at most `maxInputBytes` (human-ruled 16
    *     MiB cap).
    * Sizes and the total are checked before any file content is read; SHA-256 values afterwards.
    */
  private[pipeline] def checkInputs(
      settings: PipelineSettings,
      req: PipelineRequest
  ): Vector[InputFile] =
    val l = settings.limits
    val seed = req.seed
    val dblp: Vector[(String, Vector[Path])] = seed match
      case x: DblpXmlSeed =>
        Vector("dblp-xml" -> x.files) ++
          x.entityTable.map(t => "entity-table" -> Vector(t._1)).toVector
      case s: DblpSparqlSeed =>
        Vector("sparql-works" -> s.worksFiles, "sparql-authorships" -> s.authorshipsFiles)
    val dblpRoles = dblp.map((role, ps) =>
      (seed.inputRoot, ps, role, SourceType.DBLP, seed.snapshot, seed.charset)
    )
    val sourceRoles = req.sources.toVector.flatMap(src =>
      src.roles.map((t, r) =>
        (src.inputRoot, r.files, s"${t.namespace}-envelope", t, r.snapshot, StandardCharsets.UTF_8)
      )
    )
    val roles = dblpRoles ++ sourceRoles
    roles.foreach((_, ps, role, _, _, _) =>
      if ps.isEmpty then fail(s"input role $role has no file")
    )
    val named = roles.flatMap((_, ps, _, _, _, _) => ps.map(_.toAbsolutePath.normalize))
    named.groupBy(identity).collect { case (p, xs) if xs.size > 1 => p }.toVector.sorted match
      case Vector() => ()
      case dups     => fail(s"input files named more than once: ${dups.mkString(", ")}")
    // ServiceLoader codecs are always registered by extension (see LocalJobConf), so the codec an
    // input would be read with is checked here. Local runs read uncompressed inputs only.
    val codecs = new org.apache.hadoop.io.compress.CompressionCodecFactory(
      new org.apache.hadoop.conf.Configuration()
    )
    // pass 1: metadata only (no content is read before every size and the total are accepted)
    val sized = roles.flatMap { (root, ps, role, source, snapshot, charset) =>
      canonical(root, ps).map { p =>
        if !Files.isRegularFile(p) then fail(s"input $p is not a regular file")
        val hp = h(p).toString
        if hp.exists(c => c == ',' || c == ';') then
          fail(s"input $p: a path containing ',' or ';' is not supported (MultipleInputs)")
        val codec = Option(codecs.getCodec(h(p))).map(_.getClass.getName)
        if !LocalJobConf.allowedInputCodec(codec) then
          fail(s"input $p would be decoded with ${codec.getOrElse("?")}; only pure-Java codecs")
        if codec.isDefined then fail(s"input $p is compressed; local runs read uncompressed inputs")
        val size = Files.size(p)
        if (role.startsWith("sparql") || role.endsWith("envelope")) && size > l.maxEnvelopeBytes
        then fail(s"$p: $size bytes > maxEnvelopeBytes ${l.maxEnvelopeBytes}")
        if role == "entity-table" && size > l.maxDtdBytes then
          fail(s"$p: $size bytes > maxDtdBytes ${l.maxDtdBytes}")
        (root, p, size, role, source, snapshot, charset)
      }
    }
    val total = sized.map(_._3).sum
    if total > l.maxInputBytes then
      fail(
        s"inputs total $total bytes over ${sized.size} files > maxInputBytes ${l.maxInputBytes}"
      )
    // pass 2: content digests
    val checked = sized.map { (root, p, size, role, source, snapshot, charset) =>
      val bytes = Files.readAllBytes(p)
      if bytes.length.toLong != size then fail(s"input $p changed size while being checked")
      InputFile(relative(root, p), size, Hashing.sha256Hex(bytes), role, source, snapshot, charset)
    }
    seed match
      case x: DblpXmlSeed =>
        x.entityTable.foreach { (p, sha) =>
          EntityTable
            .load(Files.readAllBytes(p), sha, l.maxDtdBytes, l.maxDtdEntities)
            .fold(e => fail(s"entity table $p: $e"), identity)
        }
      case _ => ()
    checked

  private def taskConf(
      req: PipelineRequest,
      s: PipelineSettings,
      runId: RunId,
      pathBase: Path,
      inputRunIds: Vector[RunId],
      charset: Option[Charset]
  ): TaskConf =
    val seed = req.seed
    val table = seed match
      case x: DblpXmlSeed => x.entityTable
      case _              => None
    TaskConf(
      runId = runId,
      snapshot = seed.snapshot,
      snapshotYear = seed.snapshotYear,
      stepVersion = s.stepVersion,
      pathBase = pathBase.toAbsolutePath.normalize.toString,
      charset = charset,
      entityTablePath = table.map(t => h(t._1).toString),
      entityTableSha256 = table.map(_._2),
      limits = s.limits,
      largeTeamThreshold = s.ingestion.largeTeamThreshold,
      minYear = s.ingestion.minYear,
      maxPairExpansionTeamSize = s.ingestion.maxPairExpansionTeamSize,
      blockingVersion = s.blocking.version,
      maxBlockSize = s.blocking.maxBlockSize,
      coauthorContextMaxTeamSize = s.blocking.coauthorContextMaxTeamSize,
      recordTypes = s.recordTypes.toSet,
      inputRunIds = inputRunIds,
      sourceSnapshots =
        req.sources.toVector.flatMap(_.files).map((t, _, snap) => t.namespace -> snap).toMap
    )

  /** Runs one job: never started after a stop condition; monitored every `pollMillis`; on the run
    * deadline, a cancellation, an interrupt of the calling thread or the per-job timeout, the job
    * is killed and its termination awaited (bounded) before the stop is thrown.
    */
  private def runJob(
      ctx: Ctx,
      layout: OutputLayout,
      settings: PipelineSettings,
      base: org.apache.hadoop.conf.Configuration,
      pj: PipelineJob,
      tc: TaskConf
  )(configure: Job => Unit): JobOutcome =
    ctx.checkStop()
    val conf = new org.apache.hadoop.conf.Configuration(base)
    TaskConf.write(conf, tc)
    val job = Job.getInstance(conf, s"scholarchain-${pj.dirName}-${layout.runId.value}")
    configure(job)
    ctx.control.beforeSubmit(pj, job)
    ctx.checkStop()
    ctx.launch(pj) // recorded before submission: a failed submission still counts as launched
    val h = ctx.control.wrapJob(pj, HadoopJobHandle(job))
    val active = Some(pj -> h)
    val timeout = settings.limits.jobTimeoutSeconds
    var interrupted = false
    // from here on, EVERY exit goes through ctx.abort: kill if needed, bounded wait, quarantine
    try
      ctx.inDoubt = Some(pj) // before the attempt: a throwing submit may still have started it
      h.submit()
      val jobDeadline = System.nanoTime() + timeout.toLong * 1000000000L
      while !h.isComplete do
        ctx.control.stopCause match
          case Some((cause, detail)) => ctx.abort(cause, detail, active, None)
          case None                  =>
            if interrupted then
              ctx.abort(StopCause.Cancelled, "pipeline thread interrupted", active, None)
            if System.nanoTime() > jobDeadline then
              ctx.abort(StopCause.JobTimeout, s"timed out after $timeout s", active, None)
        try Thread.sleep(ctx.control.pollMillis)
        catch case _: InterruptedException => interrupted = true
      ctx.inDoubt = None // isComplete returned true: completion positively observed
      val counters = collect(h.counters)
      if !h.isSuccessful then
        val f = JobFailed(pj, h.failureInfo, counters)
        ctx.abort(StopCause.JobUnsuccessful, f.detail, active, Some(f), counters)
      // an empty dataset is an empty directory, never a missing one
      Dataset.of(pj).foreach(d => Files.createDirectories(layout.datasetDir(pj, d)))
      ctx.complete(pj)
      JobOutcome(pj, counters)
    catch
      case e: PipelineStopped               => throw e // cleanup done
      case e: JobFailed if e.stop.isDefined => throw e // cleanup done
      // a failure that escaped a cleanup (already quarantined): never cleaned up again
      case e: Throwable if ctx.q.reason.isDefined => throw e
      case e: Throwable                           =>
        ctx.abort(StopCause.Error, s"${pj.dirName}: $e", active, Some(e))
    finally if interrupted then Thread.currentThread.interrupt()

  private def collect(c: HCounters): Map[String, Map[String, Long]] =
    if c == null then Map.empty
    else
      c.asScala.toVector.flatMap { g =>
        val name = g.getName
        val keep: String => Boolean =
          if name.startsWith(Counters.Prefix) then _ => true
          else if name.endsWith("TaskCounter") then FrameworkCounters.contains
          else _ => false
        val values = g.asScala.toVector.collect {
          case ctr if keep(ctr.getName) => ctr.getName -> ctr.getValue
        }
        if values.isEmpty then None else Some(name -> values.toMap)
      }.toMap

  /** Part files of a dataset directory, by name. */
  def partFiles(dir: Path): Vector[Path] =
    if !Files.isDirectory(dir) then Vector.empty
    else
      val s = Files.list(dir)
      try
        s.iterator()
          .asScala
          .filter(p => p.getFileName.toString.startsWith("part-"))
          .toVector
          .sortBy(_.getFileName.toString)
      finally s.close()

  def lines(file: Path): Vector[String] =
    Files.readAllLines(file, StandardCharsets.UTF_8).asScala.toVector.filter(_.nonEmpty)

  private def summarize(layout: OutputLayout, job: PipelineJob, d: Dataset): DatasetSummary =
    val dir = layout.datasetDir(job, d)
    val files = partFiles(dir)
    DatasetSummary(
      job,
      d,
      dir,
      files.map(_.getFileName.toString),
      files.map(countLines).sum
    )

  /** Non-empty lines of a file, counted while streaming (a dataset is never loaded to count it). */
  def countLines(file: Path): Long =
    val in = Files.newBufferedReader(file, StandardCharsets.UTF_8)
    try
      var n = 0L
      var line = in.readLine()
      while line != null do
        if line.nonEmpty then n += 1
        line = in.readLine()
      n
    finally in.close()

  private def writeCreateOnly(file: Path, content: String): Unit =
    Files.createDirectories(file.getParent)
    Files.writeString(
      file,
      content + "\n",
      StandardCharsets.UTF_8,
      StandardOpenOption.CREATE_NEW,
      StandardOpenOption.WRITE
    )

  private def manifestLine(
      req: PipelineRequest,
      settings: PipelineSettings,
      runId: RunId,
      step: String,
      inputs: Vector[InputFile],
      parents: Vector[RunId]
  ): String =
    val jobs = PipelineJob.values.toVector.filter(_.ingestion == (step == IngestStep))
    val m = RunManifest(
      runId = runId,
      parentRunIds = parents,
      step = step,
      stepVersion = settings.stepVersion,
      codeRevision = req.codeRevision,
      configVersion = 1,
      configHash = "sha256:" + Hashing.sha256Hex(
        settings.canonicalLines.mkString("\n").getBytes(StandardCharsets.UTF_8)
      ),
      inputs = inputs.map(f =>
        DatasetInput(
          sourceType = f.sourceType,
          snapshot = f.snapshot,
          checksum = "sha256:" + f.sha256,
          uri = f.relPath,
          selection = Some(s"role=${f.role};charset=${f.charset.name}")
        )
      ),
      parameters = (settings.canonicalLines.map { l =>
        val i = l.indexOf('=')
        l.substring(0, i) -> l.substring(i + 1)
      } ++ Vector(
        "input.dblp.charset" -> req.seed.charset.name,
        "input.snapshotYear" -> req.seed.snapshotYear.toString,
        "hadoop.nativeCodeLoaded" -> NativeCodeLoader.isNativeCodeLoaded.toString
      ) ++ req.attestation.toVector.flatMap(_.parameters)).toMap,
      outputSchemaVersions = jobs.flatMap(Dataset.of).map(_.schemaVersion).distinct.sorted,
      createdAt = Instant.now().toString
    )
    Wire.encode(m).fold(f => fail(s"run manifest: ${f.mkString("; ")}"), identity)
