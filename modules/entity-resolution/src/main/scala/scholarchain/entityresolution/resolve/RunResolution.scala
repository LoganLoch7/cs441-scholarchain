package scholarchain.entityresolution.resolve

import java.nio.file.{Files, Path, Paths}
import java.time.Instant
import java.time.temporal.ChronoUnit

import scala.util.Try

import scholarchain.core.blocking.CandidateEntityKind
import scholarchain.core.id.RunId
import scholarchain.core.json.ScholarJson
import scholarchain.entityresolution.io.{MetadataPool, RunInputs}
import scholarchain.entityresolution.review.ReviewInputs

/** Entry point of one ER run (one entity kind; gap G1):
  *
  * {{{
  * RunResolution --kind RESEARCHER|WORK --config <kind config> --out <new dir>
  *   --code-revision <40-hex git SHA> [--run-id run-<uuid4>] [--created-at <instant>]
  *   [--issued-registry <issued-researcher-id jsonl>] [--tree-state clean|dirty|unknown]
  *   [--extra-identifiers <er-extra-identifier-v1 jsonl>]
  *   [--adjudicator none-unavailable|bedrock-converse] [--adapter-config <er-llm-adapter-config-v2>]
  *   <runDir> <runDir>
  * }}}
  *
  * `--adjudicator` (p0r8, ER-9) defaults to `none-unavailable`. `bedrock-converse` selects the
  * production adapter ([[BedrockConverseAdjudicator]]) and REQUIRES `--adapter-config`; a config
  * without `bedrock-converse` is refused (no partial configuration).
  *
  * `--tree-state` is the caller's attestation of the working tree at `--code-revision` (default
  * `unknown`); the module code digest is computed from the running code ([[CodeIdentity]]).
  * `--issued-registry` is the previous run's CUMULATIVE `issued-researcher-id` dataset (RESEARCHER
  * runs only; refused for `--kind WORK`).
  *
  * Reads one source run and one blocking run, verifies everything (fail closed), decides every
  * candidate pair, clusters, and writes the outputs create-only (`--out` must not exist or must be
  * empty; files are created new and made read-only), streaming each dataset record by record (HA21;
  * the inputs, decisions and clustering structures stay in memory). The adjudicator is
  * [[Adjudicator.Unavailable]] unless the production adapter is selected explicitly.
  */
object RunResolution:
  final class ResolutionFailed(message: String) extends RuntimeException(message)

  final case class Args(
      kind: CandidateEntityKind,
      config: Path,
      out: Path,
      codeRevision: String,
      runId: Option[RunId],
      createdAt: Option[String],
      issuedRegistry: Option[Path],
      runDirs: Vector[Path],
      treeState: String = "unknown",
      /** `--extra-identifiers`: the module-local `er-extra-identifier-v1` input (gap G7). */
      extraIdentifiers: Option[Path] = None,
      /** `--adjudicator` (ER-9): `none-unavailable` (default) or `bedrock-converse`. */
      adjudicator: String = NoAdjudicator,
      /** `--adapter-config` (ER-9): required with, and only with, `bedrock-converse`. */
      adapterConfig: Option[Path] = None
  )

  val NoAdjudicator = "none-unavailable"
  val BedrockConverse = "bedrock-converse"
  val Adjudicators: Set[String] = Set(NoAdjudicator, BedrockConverse)

  def parseArgs(args: Vector[String]): Either[Vector[String], Args] =
    val usage = Vector(
      "usage: RunResolution --kind RESEARCHER|WORK --config FILE --out DIR --code-revision SHA " +
        "[--run-id ID] [--created-at INSTANT] [--issued-registry FILE] " +
        "[--tree-state clean|dirty|unknown] [--extra-identifiers FILE] " +
        "[--adjudicator none-unavailable|bedrock-converse] [--adapter-config FILE] RUNDIR RUNDIR"
    )
    def loop(
        rest: List[String],
        opts: Map[String, String],
        pos: Vector[String]
    ): Either[Vector[String], (Map[String, String], Vector[String])] =
      rest match
        case Nil                                  => Right((opts, pos))
        case k :: v :: tail if k.startsWith("--") =>
          if opts.contains(k) then Left(Vector(s"$k given twice"))
          else loop(tail, opts + (k -> v), pos)
        case k :: Nil if k.startsWith("--") => Left(Vector(s"$k needs a value"))
        case p :: tail                      => loop(tail, opts, pos :+ p)
    loop(args.toList, Map.empty, Vector.empty).flatMap { (o, pos) =>
      val known =
        Set(
          "--kind",
          "--config",
          "--out",
          "--code-revision",
          "--run-id",
          "--created-at",
          "--issued-registry",
          "--tree-state",
          "--extra-identifiers",
          "--adjudicator",
          "--adapter-config"
        )
      val unknown = o.keySet.diff(known).toVector.sorted
      if unknown.nonEmpty then Left(unknown.map(u => s"unknown option $u") ++ usage)
      else
        val kind = o.get("--kind").flatMap(k => CandidateEntityKind.values.find(_.toString == k))
        val sha = o.get("--code-revision").filter(_.matches("[0-9a-f]{40}"))
        val runId = o.get("--run-id").map(RunId.parse)
        val created = o.get("--created-at").map(t => Try(Instant.parse(t)).map(_ => t))
        val tree = o.getOrElse("--tree-state", "unknown")
        val adj = o.getOrElse("--adjudicator", NoAdjudicator)
        val errs = Vector(
          Option.when(!Adjudicators(adj))(
            s"--adjudicator must be one of ${Adjudicators.toVector.sorted.mkString(", ")}"
          ),
          Option.when(adj == BedrockConverse && !o.contains("--adapter-config"))(
            "--adjudicator bedrock-converse requires --adapter-config (no defaults)"
          ),
          Option.when(adj != BedrockConverse && o.contains("--adapter-config"))(
            "--adapter-config is only valid with --adjudicator bedrock-converse"
          ),
          Option.when(kind.isEmpty)("--kind must be RESEARCHER or WORK"),
          Option.when(kind.contains(CandidateEntityKind.WORK) && o.contains("--issued-registry"))(
            "--issued-registry applies to RESEARCHER runs only (works issue no ResearcherId)"
          ),
          Option.when(!o.contains("--config"))("--config is required"),
          Option.when(!o.contains("--out"))("--out is required"),
          Option.when(sha.isEmpty)("--code-revision must be a 40-hex git SHA"),
          runId.collect { case Left(e) => e },
          created.collect { case scala.util.Failure(_) =>
            "--created-at is not an ISO-8601 instant"
          },
          Option.when(!CodeIdentity.TreeStates(tree))(
            "--tree-state must be clean, dirty or unknown"
          ),
          Option.when(pos.size != 2)("exactly two run directories are required")
        ).flatten
        if errs.nonEmpty then Left(errs ++ usage)
        else
          Right(
            Args(
              kind.get,
              Paths.get(o("--config")),
              Paths.get(o("--out")),
              sha.get,
              runId.flatMap(_.toOption),
              created.flatMap(_.toOption),
              o.get("--issued-registry").map(Paths.get(_)),
              pos.map(Paths.get(_)),
              tree,
              o.get("--extra-identifiers").map(Paths.get(_)),
              adj,
              o.get("--adapter-config").map(Paths.get(_))
            )
          )
    }

  private def readRegistry(p: Path): Either[Vector[String], Vector[IssuedResearcherId]] =
    Try(Files.readAllBytes(p)).toEither.left
      .map(e => Vector(s"$p: cannot read (${e.getClass.getSimpleName})"))
      .flatMap(b => RunInputs.utf8(b).flatMap(RunInputs.lines).left.map(e => Vector(s"$p: $e")))
      .flatMap { ls =>
        val parsed = ls.zipWithIndex.map((l, i) =>
          Try(ScholarJson.read[IssuedResearcherId](l)).toEither.left
            .map(e => s"$p:${i + 1}: ${e.getMessage}")
        )
        val errs = parsed.collect { case Left(e) => e }
        if errs.nonEmpty then Left(errs) else Right(parsed.collect { case Right(r) => r })
      }

  /** Runs one ER invocation in memory (no writes): the IN-MEMORY TEST SEAM. It is [[prepare]]
    * followed by the shared streaming writer into a [[MemorySink]] ([[RunOutputs.inMemory]]), so
    * its bytes are exactly those [[run]] writes to disk; the production run never calls it.
    */
  def resolve(
      a: Args,
      adjudicator: Adjudicator,
      extras: Vector[ExtraIdentifier],
      inputSharing: MetadataPool.Limits = MetadataPool.Default
  ): Either[Vector[String], RunOutput] =
    prepare(a, adjudicator, extras, inputSharing).flatMap(RunOutputs.inMemory)

  /** Resolves one ER invocation and plans its outputs (nothing is written or serialized beyond the
    * run manifest). `extras` are given programmatically (tests); a run with `--extra-identifiers`
    * reads them from that file instead (both at once is refused). `inputSharing` (HA18) bounds this
    * invocation's metadata pool for the input load ([[ReviewInputs.load]]);
    * [[MetadataPool.Disabled]] is the test seam. It never changes a value.
    */
  def prepare(
      a: Args,
      adjudicator: Adjudicator,
      extras: Vector[ExtraIdentifier],
      inputSharing: MetadataPool.Limits = MetadataPool.Default
  ): Either[Vector[String], OutputPlan] =
    for
      _ <- AdjudicatorIdentity.refusal(adjudicator).toLeft(()).left.map(Vector(_))
      lp <- LoadedPolicy.load(a.kind, a.config)
      code <- CodeIdentity.current(a.codeRevision, a.treeState)
      prior <- a.issuedRegistry.fold(Right(Vector.empty))(readRegistry)
      file <- a.extraIdentifiers match
        case Some(_) if extras.nonEmpty =>
          Left(Vector("extra identifiers given both programmatically and by file"))
        case Some(p) => ExtraIdentifiersFile.load(p).map(Some(_))
        case None    => Right(None)
      allExtras = file.map(_.extras).getOrElse(extras)
      in <- ReviewInputs.load(a.runDirs, inputSharing)
      v <- VerifiedInputs.verify(in, lp.config.blocking, allExtras)
      _ <- ExtraIdentifiersFile.checkAgainst(allExtras, v.sigs) match
        case Vector() => Right(())
        case errs     => Left(errs)
      ctx = RunContext(
        a.kind,
        lp.policy,
        a.runId.getOrElse(RunId.fresh()),
        a.createdAt.getOrElse(Instant.now().truncatedTo(ChronoUnit.MILLIS).toString),
        adjudicator,
        LlmCache(),
        allExtras,
        extrasFileSha256 = file.map(_.fileSha256)
      )
      _ <- Either.cond(
        !v.parents.contains(ctx.runId),
        (),
        Vector("the ER run ID must differ from its input runs")
      )
      decided = Resolver.decide(v, ctx)
      _ <- RunOutputs.validateAll(decided.map(_.decision)) match
        case Vector() => Right(())
        case errs     => Left(errs)
      cr =
        if a.kind == CandidateEntityKind.RESEARCHER then
          Clustering.researchers(v, ctx, decided, prior)
        else Clustering.works(v, ctx, decided)
      out <- RunOutputs.plan(v, ctx, lp, a.codeRevision, decided, cr, Some(code))
    yield out

  /** The adjudicator `a` selects (ER-9): [[Adjudicator.Unavailable]] by default; the production
    * Bedrock Converse adapter with the given transport and credentials provider when
    * `--adjudicator bedrock-converse` and a valid `--adapter-config` are given. The adapter's
    * concurrent-call bound is the kind configuration's `operations.maxConcurrentLlmCalls`.
    */
  def adjudicatorFor(
      a: Args,
      transport: => LlmTransport,
      credentials: CredentialsProvider
  ): Either[Vector[String], Adjudicator] =
    adjudicatorWith(a, _ => transport, credentials)

  /** As [[adjudicatorFor]], with the transport built from the loaded adapter configuration (ER-9c:
    * the production JDK transport uses the configured connect timeout and response limit).
    */
  def adjudicatorWith(
      a: Args,
      transport: AdapterConfig => LlmTransport,
      credentials: CredentialsProvider
  ): Either[Vector[String], Adjudicator] =
    (a.adjudicator, a.adapterConfig) match
      case (NoAdjudicator, None)         => Right(Adjudicator.Unavailable)
      case (BedrockConverse, Some(path)) =>
        for
          cfg <- AdapterConfig.load(path)
          lp <- LoadedPolicy.load(a.kind, a.config)
        yield BedrockConverseAdjudicator(
          cfg,
          transport(cfg),
          credentials,
          lp.config.operations.maxConcurrentLlmCalls
        )
      case _ => Left(Vector("incomplete adjudicator configuration (see --adjudicator)"))

  /** The production JDK transport of a configuration. */
  def jdkTransport(cfg: AdapterConfig): LlmTransport =
    JdkHttpTransport(java.time.Duration.ofMillis(cfg.connectTimeoutMs.toLong), cfg.maxResponseBytes)

  /** ER-9c: a run interrupted before writing (for example adapter calls stopped by an interrupt)
    * writes nothing: no output directory. An interrupt while writing (HA21) stops the writer
    * between records and files and leaves an INCOMPLETE directory without a run report (and, unless
    * it came after the manifest, without a run manifest; [[RunOutputs.write]]). The interrupt flag
    * is left set.
    */
  private def notInterrupted: Either[Vector[String], Unit] =
    Either.cond(
      !Thread.currentThread().isInterrupted,
      (),
      Vector("the run was interrupted; no output was written")
    )

  /** The production run (HA21): resolves, then streams every output file to `--out` through
    * [[RunOutputs.writeTo]] (datasets first, then the run manifest and the run report; see
    * [[RunOutputs.write]] for the failure semantics). It returns the report and the written paths,
    * never file contents. A failure or interrupt while writing leaves an INCOMPLETE output
    * directory without a complete run report (nothing is deleted); the findings name it.
    */
  def run(args: Vector[String]): Either[Vector[String], (RunReport, Vector[Path])] =
    for
      _ <- notInterrupted
      a <- parseArgs(args)
      adj <- adjudicatorWith(a, jdkTransport, EnvironmentCredentialsProvider)
      plan <- prepare(a, adj, Vector.empty)
      _ <- notInterrupted
      written <- RunOutputs.writeTo(a.out, plan)
    yield written

  def main(args: Array[String]): Unit =
    val started = System.nanoTime()
    run(args.toVector) match
      case Left(errors) =>
        errors.foreach(e => Console.err.println(s"REJECTED: $e"))
        throw ResolutionFailed(s"resolution not run: ${errors.size} finding(s)")
      case Right((r, paths)) =>
        println(
          s"run ${r.runId} ${r.entityKind} policy ${r.policy.policyVersion} digest ${r.kindPolicyDigest}"
        )
        r.candidates.foreach(c => println(s"candidates ${c.key.mkString(" ")}: ${c.count}"))
        r.decisions.foreach(c => println(s"decisions ${c.key.mkString(" ")}: ${c.count}"))
        r.reasonCodes.foreach(c => println(s"reason ${c.key.mkString(" ")}: ${c.count}"))
        println(s"llm ${ScholarJson.write(r.llm)}")
        println(s"clusters ${ScholarJson.write(r.clusters)}")
        r.reviewQueue.foreach(c => println(s"review ${c.key.mkString(" ")}: ${c.count}"))
        r.outputs.foreach(o => println(s"output ${o.name} records=${o.records} sha256=${o.sha256}"))
        paths.foreach(p => println(s"wrote $p"))
        // audit output: the classpath roots the code identity (CodeIdentity.MethodId, currently
        // er-code-digest-v6) hashed in this (forked) JVM
        println(s"jdk ${CodeIdentity.jdkDescription} (not hashed)")
        CodeIdentity
          .runningLayout()
          .foreach(
            _.foreach((k, p, key) => println(s"classpath $k $p ${key}".trim))
          )
        println(f"runtime ${(System.nanoTime() - started) / 1e6}%.0f ms")
