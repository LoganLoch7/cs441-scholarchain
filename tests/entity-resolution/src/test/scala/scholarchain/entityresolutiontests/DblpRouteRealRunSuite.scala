package scholarchain.entityresolutiontests

import java.nio.file.{Files, LinkOption, Path, Paths}

import scala.concurrent.duration.Duration
import scala.jdk.CollectionConverters.*

import scholarchain.entityresolution.io.DblpRoute
import scholarchain.entityresolution.review.ReviewInputs

// HA14, OPT-IN and READ-ONLY: ReviewInputs.load on real Hadoop runs. Skipped unless the environment
// variables (or the system properties in brackets) are set:
//   - XML route: SCHOLARCHAIN_IKDD_INGEST [scholarchain.ikdd.ingest] = the XML-route ingest run
//     directory (run=<id>), SCHOLARCHAIN_IKDD_DERIVE [scholarchain.ikdd.derive] = its blocking run;
//   - SPARQL route: SCHOLARCHAIN_IKDD_SPARQL_INGEST [scholarchain.ikdd.sparqlIngest] and
//     SCHOLARCHAIN_IKDD_SPARQL_DERIVE [scholarchain.ikdd.sparqlDerive] = the Phase 4 runs.
// Nothing is written anywhere: the loader only reads, and every test compares a listing of both run
// directories (relative path, size, modification time) before and after the load.
class DblpRouteRealRunSuite extends munit.FunSuite:
  override def munitTimeout: Duration = Duration(20, "min")

  private def setting(prop: String, env: String): Option[Path] =
    sys.props.get(prop).orElse(sys.env.get(env)).filter(_.trim.nonEmpty).map(Paths.get(_))

  private def pair(ingest: (String, String), derive: (String, String)): Option[(Path, Path)] =
    for
      i <- setting(ingest._1, ingest._2)
      d <- setting(derive._1, derive._2)
    yield (i, d)

  private val xmlRuns = pair(
    "scholarchain.ikdd.ingest" -> "SCHOLARCHAIN_IKDD_INGEST",
    "scholarchain.ikdd.derive" -> "SCHOLARCHAIN_IKDD_DERIVE"
  )
  private val sparqlRuns = pair(
    "scholarchain.ikdd.sparqlIngest" -> "SCHOLARCHAIN_IKDD_SPARQL_INGEST",
    "scholarchain.ikdd.sparqlDerive" -> "SCHOLARCHAIN_IKDD_SPARQL_DERIVE"
  )

  /** (relative path, size, mtime) of every entry below `root` (links are not followed). */
  private def listing(root: Path): Vector[(String, Long, Long)] =
    val walk = Files.walk(root)
    try
      walk
        .iterator()
        .asScala
        .map { p =>
          val regular = Files.isRegularFile(p, LinkOption.NOFOLLOW_LINKS)
          val size = if regular then Files.size(p) else -1L
          val mtime = Files.getLastModifiedTime(p, LinkOption.NOFOLLOW_LINKS).toMillis
          (root.relativize(p).toString, size, mtime)
        }
        .toVector
        .sortBy(_._1)
    finally walk.close()

  private def same(a: Path, b: Path): Boolean =
    a.toAbsolutePath.normalize == b.toAbsolutePath.normalize

  private def check(runs: (Path, Path), route: DblpRoute): Unit =
    val (ingest, derive) = runs
    assert(Files.isDirectory(ingest), s"$ingest is not a directory")
    assert(Files.isDirectory(derive), s"$derive is not a directory")
    val before = (listing(ingest), listing(derive))
    val other = DblpRoute.all.filterNot(_ == route).map(_.job)
    try
      val in = ReviewInputs.load(Vector(ingest, derive)) match
        case Right(v) => v
        case Left(es) =>
          fail(s"ReviewInputs.load refused the real runs (${es.size} findings): ${es.take(20)}")
      assertEquals(in.dblpRoute, route)
      assert(same(in.sourceRun.root, ingest), s"source run is ${in.sourceRun.root}, not $ingest")
      assert(same(in.blockingRun.root, derive), s"blocking run is ${in.blockingRun.root}")
      assertEquals(DblpRoute.present(in.sourceRun), Vector(route))
      assertEquals(DblpRoute.present(in.blockingRun), Vector.empty[DblpRoute])
      // work and dblp-work-metadata were read from the chosen job only
      val sourceFiles = in.files.filter(_.runId == in.sourceRun.runId.value)
      val dblpFiles = sourceFiles.filter(_.path.startsWith("jobs/dblp-"))
      val job = s"jobs/${route.job}"
      val dirs = dblpFiles.map(_.path.split('/').take(3).mkString("/")).distinct.sorted
      assertEquals(dirs, Vector(s"$job/dblp-work-metadata", s"$job/work"))
      assert(!in.files.exists(f => other.exists(f.path.contains)), in.files.map(_.path).toString)
      assert(in.works.nonEmpty, "no work record")
      assert(in.metadata.nonEmpty, "no dblp-work-metadata record")
      assert(in.works.forall(_.origin.path.startsWith(s"$job/work/")))
      assert(in.metadata.forall(_.origin.path.startsWith(s"$job/dblp-work-metadata/")))
      val workRecords = dblpFiles.filter(_.path.startsWith(s"$job/work/")).map(_.records).sum
      assertEquals(in.works.size.toLong, workRecords)
    finally
      assertEquals(listing(ingest), before._1, s"$ingest changed during the read")
      assertEquals(listing(derive), before._2, s"$derive changed during the read")

  test("real XML-route runs: ReviewInputs.load succeeds, route Xml, DBLP read from the XML job") {
    assume(
      xmlRuns.isDefined,
      "opt-in, SKIPPED: set SCHOLARCHAIN_IKDD_INGEST and SCHOLARCHAIN_IKDD_DERIVE"
    )
    check(xmlRuns.get, DblpRoute.Xml)
  }

  test("real Phase 4 SPARQL-route runs: ReviewInputs.load succeeds, route Sparql") {
    assume(
      sparqlRuns.isDefined,
      "opt-in, SKIPPED: set SCHOLARCHAIN_IKDD_SPARQL_INGEST and SCHOLARCHAIN_IKDD_SPARQL_DERIVE"
    )
    check(sparqlRuns.get, DblpRoute.Sparql)
  }
