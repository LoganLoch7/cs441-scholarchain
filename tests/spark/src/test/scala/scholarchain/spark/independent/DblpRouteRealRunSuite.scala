package scholarchain.spark.independent

import java.nio.file.{Files, LinkOption, Path, Paths}

import scala.jdk.CollectionConverters.*

import org.apache.hadoop.conf.Configuration

import scholarchain.spark.RunCollaborationAnalysis
import scholarchain.spark.io.{DblpRoute, InputKind, InputPaths}
import scholarchain.spark.jobs.InputDefect

/** HA14, OPT-IN and READ-ONLY: the Spark entry point's route decision
  * (`RunCollaborationAnalysis.resolveDblpRoute`, on the local file system) on real Hadoop ingest
  * runs. No Spark session is used. Skipped unless set (environment variable, or the system property
  * in brackets):
  *   - SCHOLARCHAIN_IKDD_INGEST [scholarchain.ikdd.ingest]: the XML-route ingest run (expect Xml);
  *   - SCHOLARCHAIN_IKDD_SPARQL_INGEST [scholarchain.ikdd.sparqlIngest]: the Phase 4 SPARQL ingest
  *     run (expect Sparql).
  * Nothing is written: the decision only stats paths, and each test compares a listing of the run's
  * `jobs/` tree (two levels) before and after.
  */
class DblpRouteRealRunSuite extends munit.FunSuite:
  private def setting(prop: String, env: String): Option[Path] =
    sys.props.get(prop).orElse(sys.env.get(env)).filter(_.trim.nonEmpty).map(Paths.get(_))

  private val xmlIngest = setting("scholarchain.ikdd.ingest", "SCHOLARCHAIN_IKDD_INGEST")
  private val sparqlIngest =
    setting("scholarchain.ikdd.sparqlIngest", "SCHOLARCHAIN_IKDD_SPARQL_INGEST")

  private def listing(root: Path): Vector[(String, Long)] =
    val walk = Files.walk(root, 2)
    try
      walk.iterator().asScala.toVector.sorted.map { p =>
        root.relativize(p).toString -> Files
          .getLastModifiedTime(p, LinkOption.NOFOLLOW_LINKS)
          .toMillis
      }
    finally walk.close()

  private def check(ingest: Path, route: DblpRoute): Unit =
    assert(Files.isDirectory(ingest.resolve("jobs")), s"$ingest has no jobs directory")
    val before = listing(ingest.resolve("jobs"))
    try
      val base = InputPaths(ingest.toString, "/unused/derive", "/unused/er-r", "/unused/er-w")
      val p =
        try RunCollaborationAnalysis.resolveDblpRoute(base, new Configuration())
        catch case e: InputDefect => fail(s"route refused for $ingest: ${e.getMessage}")
      assertEquals(p.dblpRoute, Some(route))
      val job = s"$ingest/jobs/${route.job}"
      assertEquals(p.dataset(InputKind.Work), s"$job/work")
      assertEquals(p.dataset(InputKind.Metadata), s"$job/dblp-work-metadata")
      assert(Files.isDirectory(Paths.get(s"$job/work")), s"$job/work")
      assert(Files.isDirectory(Paths.get(s"$job/dblp-work-metadata")), s"$job/dblp-work-metadata")
      DblpRoute.values.filterNot(_ == route).foreach { other =>
        assert(!Files.exists(ingest.resolve(s"jobs/${other.job}")), s"the run has ${other.job}")
      }
    finally assertEquals(listing(ingest.resolve("jobs")), before, s"$ingest changed")

  test("real XML-route ingest run: the route is Xml with the XML job's dataset paths") {
    assume(xmlIngest.isDefined, "opt-in, SKIPPED: set SCHOLARCHAIN_IKDD_INGEST")
    check(xmlIngest.get, DblpRoute.Xml)
  }

  test("real Phase 4 SPARQL ingest run: the route is Sparql") {
    assume(sparqlIngest.isDefined, "opt-in, SKIPPED: set SCHOLARCHAIN_IKDD_SPARQL_INGEST")
    check(sparqlIngest.get, DblpRoute.Sparql)
  }
