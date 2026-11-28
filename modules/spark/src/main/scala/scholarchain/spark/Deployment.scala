package scholarchain.spark

import java.net.URI

import scala.util.Try

/** Where a run executes (`--deployment`; D8 amendment A1). Local, the default (no `--deployment`,
  * or `--deployment local`), keeps D8 unchanged: only a local master is accepted and the run
  * records exactly the parameters it recorded before the amendment. EmrServerless (`--deployment
  * emr-serverless`, for the bounded EMR validation only) runs on the managed master supplied by EMR
  * Serverless: `--master` is a usage error, the session is built without `.master(...)`, a session
  * whose effective master is local is refused, and every path argument must be a remote URI
  * ([[Deployment.remoteUri]]).
  */
enum Deployment(val wire: String):
  case Local extends Deployment("local")
  case EmrServerless extends Deployment("emr-serverless")

object Deployment:
  def parse(s: String): Option[Deployment] = values.find(_.wire == s)

  /** Run-manifest keys recorded only by emr-serverless runs (absent from local runs) and never part
    * of the configHash (like `spark.master` and `spark.sparkVersion`), so the configHash of an EMR
    * run equals the one of a local run with the same analysis parameters and code identity.
    */
  val DeploymentKey = "spark.deployment"
  val ApplicationIdKey = "spark.applicationId"
  val ApplicationArtifactKey = "spark.applicationArtifactSha256"
  val Keys: Set[String] = Set(DeploymentKey, ApplicationIdKey, ApplicationArtifactKey)

  /** Every path-valued option; with emr-serverless each one must pass [[remoteUri]]. */
  val PathOptions: Vector[String] = Vector(
    "--ingest-run",
    "--derive-run",
    "--er-researcher-run",
    "--er-work-run",
    "--er-link-run",
    "--out",
    "--checkpoint-dir",
    "--path-pairs"
  )

  /** The stderr line an emr-serverless run writes after it has finished (shutdown-hook logging may
    * follow it), so that the exit code survives in the driver log.
    */
  def exitCodeLine(code: Int): String = s"scholarchain-exit-code $code"

  /** A master that runs inside the driver JVM (`local`, `local[...]`, `local-cluster[...]`). */
  def isLocalLike(master: String): Boolean = master.trim.toLowerCase.startsWith("local")

  /** `v` with ONE trailing '/' removed, if that is an absolute hierarchical URI whose scheme is not
    * `file`, with an authority (bucket or host), a non-empty path whose segments are neither empty
    * nor `.` or `..`, no '%' escape, no query and no fragment; else Left(reason).
    */
  def remoteUri(v: String): Either[String, String] =
    val s = v.stripSuffix("/")
    Try(URI(s)).toOption.toRight("is not a valid URI").flatMap { u =>
      val scheme = Option(u.getScheme)
      val authority = Option(u.getRawAuthority).filter(_.nonEmpty)
      val path = Option(u.getRawPath).getOrElse("")
      val segments = path.split("/", -1).toVector.drop(1)
      val badSegment = segments.exists(g => g.isEmpty || g == "." || g == "..")
      val badPath = !path.startsWith("/") || segments.isEmpty || badSegment || path.contains('%')
      if scheme.isEmpty then Left("must be a scheme-qualified URI (for example s3://bucket/prefix)")
      else if scheme.exists(_.equalsIgnoreCase("file")) then Left("must not use the file scheme")
      else if u.isOpaque || authority.isEmpty then
        Left("must be an absolute URI of the form scheme://authority/path")
      else if u.getRawQuery != null || u.getRawFragment != null then
        Left("must not carry a query or a fragment")
      else if badPath then
        Left("must have a non-empty path without empty, '.' or '..' segments or '%' escapes")
      else Right(s)
    }
