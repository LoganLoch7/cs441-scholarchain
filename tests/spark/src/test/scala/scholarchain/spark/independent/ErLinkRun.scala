package scholarchain.spark.independent

import java.nio.charset.StandardCharsets.UTF_8
import java.nio.file.{Files, Path}

import UpstreamOracle.optStr

/** The `--er-link-run` configuration of a COMPLETED Spark run, as its run manifest records it
  * (modules/spark/JOBS.md section 1c "Recorded": parameter `spark.erLinkRunId`, and the projection
  * datasets `work-link` / `source-ref-membership` as `DatasetInput`s), matched against the
  * projection run directory the test was given here. Nothing is assumed: the manifest decides
  * whether a link run exists, and the given directory must be exactly the one recorded.
  */
object ErLinkRun:
  val RunIdKey = "spark.erLinkRunId"
  val Datasets: Vector[String] = Vector("work-link", "source-ref-membership")

  /** (dataset, uri) of every recorded input of a projection dataset. */
  def linkInputs(manifest: ujson.Value): Vector[(String, String)] =
    manifest("inputs").arr.toVector.flatMap { i =>
      optStr(i, "selection").toVector
        .flatMap(_.split(';').toVector)
        .find(_.startsWith("dataset="))
        .map(_.stripPrefix("dataset="))
        .filter(Datasets.contains)
        .map(_ -> i("uri").str)
    }

  /** Whether the run manifest declares an ER link run (the parameter or a projection input). */
  def declared(manifest: ujson.Value): Boolean =
    manifest("parameters").obj.contains(RunIdKey) || linkInputs(manifest).nonEmpty

  private def real(uri: String): Path = Path.of(uri.stripPrefix("file:")).toRealPath()

  /** Right(None): the run has no ER link run and none is configured (S11 unchanged). Right(Some
    * (dir)): the run declares one, `setting` names it, and it is consistent: the directory and its
    * `_manifest/run-manifest.json` exist, its runId equals `spark.erLinkRunId`, and the recorded
    * `work-link` and `source-ref-membership` inputs are exactly `dir/work-link` and
    * `dir/source-ref-membership`. Left(reason) otherwise, including a declared link run without the
    * setting and a setting for a run that declares none.
    */
  def resolve(manifest: ujson.Value, setting: Option[Path]): Either[String, Option[Path]] =
    val params = manifest("parameters").obj
    (declared(manifest), setting) match
      case (false, None)    => Right(None)
      case (false, Some(d)) =>
        Left(
          s"an ER link run ($d) is configured, but the run manifest declares none " +
            s"(no $RunIdKey, no ${Datasets.mkString("/")} input)"
        )
      case (true, None) =>
        Left(
          s"the run manifest declares an ER link run ($RunIdKey = " +
            s"${params.get(RunIdKey).map(_.str).getOrElse("<absent>")}, inputs " +
            s"${linkInputs(manifest).map(_._2).mkString(", ")}): set " +
            "scholarchain.p6.realSample.erLinkRun / SCHOLARCHAIN_P6_REAL_SAMPLE_ER_LINK_RUN to " +
            "that projection run directory"
        )
      case (true, Some(d)) =>
        val manifestFile = d.resolve("_manifest").resolve("run-manifest.json")
        if !Files.isDirectory(d) then Left(s"ER link run directory $d does not exist")
        else if !Files.isRegularFile(manifestFile) then Left(s"$manifestFile missing")
        else
          val projectionRunId = ujson.read(Files.readString(manifestFile, UTF_8))("runId").str
          val recordedRunId = params.get(RunIdKey).map(_.str)
          val inputs = linkInputs(manifest)
          val inputProblems = Datasets.flatMap { ds =>
            val want = d.resolve(ds)
            inputs.filter(_._1 == ds).map(_._2) match
              case Vector(uri) =>
                if !Files.isDirectory(want) then Vector(s"$want does not exist")
                else if !Files.exists(Path.of(uri.stripPrefix("file:"))) then
                  Vector(s"recorded $ds input $uri does not exist")
                else if real(uri) != want.toRealPath() then
                  Vector(s"recorded $ds input $uri is not $want")
                else Vector()
              case uris => Vector(s"expected one recorded $ds input, found ${uris.size}")
          }
          if !recordedRunId.contains(projectionRunId) then
            Left(s"$RunIdKey = $recordedRunId, but $manifestFile has runId $projectionRunId")
          else if inputProblems.nonEmpty then Left(inputProblems.mkString("; "))
          else Right(Some(d))

/** Decision-link roles WITH the projection's source-ref-membership-v1 rows too, written from the
  * text of core SPEC-P6-UPSTREAM-LINKS section 4 and modules/spark/JOBS.md section 1c (a):
  * counterpart lookup = a RESOLVED DBLP mention -> its researcher; a `source-author:` /
  * `orcid-record:` ref -> its membership researcher (ACTUAL cluster membership); an issued
  * ResearcherId -> itself; else not resolvable (the prefix never decides). Roles: ACCEPTED with the
  * counterpart in the same researcher -> JOINED; ACCEPTED with an unresolvable counterpart ->
  * ACCEPTED_COUNTERPART_UNRESOLVED_IN_CORE; CONFLICT -> CONFLICTING; ACCEPTED with another
  * researcher, REJECTED/UNRESOLVED and malformed counterparts -> no link. It uses
  * [[UpstreamOracle.lookup]] / [[UpstreamOracle.counterpartOutcome]] (test-engineer's own oracle),
  * never core `CounterpartLookup` or Spark code. With no membership rows it equals
  * [[Oracle.decisionLinks]] (regression-tested).
  */
object LinkRunRoles:
  val LinkedOutcomes: Set[String] =
    Set("JOINED", "ACCEPTED_COUNTERPART_UNRESOLVED_IN_CORE", "CONFLICTING")

  /** ref -> researcher from membership rows; a ref listed twice fails closed (SPEC 4). */
  def membershipIndex(rows: Seq[(String, String)]): Either[String, Map[String, String]] =
    val twice = rows.groupBy(_._1).collect { case (ref, rs) if rs.size > 1 => ref }
    if twice.nonEmpty then
      Left(s"refs in more than one membership row: ${twice.toVector.sorted.take(20)}")
    else Right(rows.toMap)

  def decisionLinks(
      decisions: Vector[Oracle.Decision],
      resolution: Map[String, Option[String]],
      membership: Map[String, String],
      issued: Set[String]
  ): Vector[Oracle.Link] =
    val mentionOwner = resolution.collect { case (m, Some(r)) => m -> r }
    for
      d <- decisions
      (m, c) <- Vector(d.source -> d.target, d.target -> d.source)
      r <- mentionOwner.get(m).toVector
      looked = UpstreamOracle.lookup(c, mentionOwner, membership, issued)
      outcome = UpstreamOracle.counterpartOutcome(d.outcome, r, c, looked)
      if LinkedOutcomes(outcome)
    yield Oracle.Link(m, r, d.id, d.outcome, outcome, c)
