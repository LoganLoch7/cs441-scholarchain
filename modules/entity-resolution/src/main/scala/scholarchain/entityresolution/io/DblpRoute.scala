package scholarchain.entityresolution.io

import java.nio.file.{Files, LinkOption}

// HA14: the supported DBLP extraction routes of a Hadoop source run (SPEC.md section 1). Both
// routes write the same core datasets with the same schemas (work-v1, dblp-work-metadata-v1); they
// differ only in the job that wrote them: `jobs/dblp-sparql-extract/` (Phase 4 SPARQL route) or
// `jobs/dblp-xml-extract/` (Hadoop native-XML route). A source run carries exactly ONE route, and
// every DBLP dataset is read from the job of that route: routes are never mixed, and a dataset
// missing from the chosen route is a finding, never a fallback to the other route. The route only
// selects WHERE the records are read; no record, check or decision depends on it.

/** A supported DBLP extraction route: the Hadoop job that wrote the DBLP datasets. */
enum DblpRoute(val job: String):
  case Sparql extends DblpRoute("dblp-sparql-extract")
  case Xml extends DblpRoute("dblp-xml-extract")

  /** `<job>/<dataset>`: how findings name a dataset of this route. */
  def label(dataset: String): String = s"$job/$dataset"

  /** The export-index path of a dataset of this route: `jobs/<job>/<dataset>`. */
  def path(dataset: String): String = s"jobs/$job/$dataset"

object DblpRoute:
  /** The DBLP datasets the module reads from the chosen route. */
  val Work = "work"
  val Metadata = "dblp-work-metadata"
  val Datasets: Vector[String] = Vector(Work, Metadata)

  val all: Vector[DblpRoute] = values.toVector

  // a trace of the route: an export-index entry of its job (any dataset), or `jobs/<job>` in the
  // run directory (directory, file or link)
  private def shows(r: RunDir, rt: DblpRoute): Boolean =
    r.datasets.exists(_.job == rt.job) ||
      Files.exists(r.root.resolve("jobs").resolve(rt.job), LinkOption.NOFOLLOW_LINKS)

  /** Every route the run shows a trace of. */
  def present(r: RunDir): Vector[DblpRoute] = all.filter(shows(r, _))

  // The single complete route of a source run, or findings: neither route present; both routes
  // present (no preference is applied); the chosen route lacks a required dataset in the export
  // index, or lists it under another path than `jobs/<job>/<dataset>`.
  def of(r: RunDir): Either[Vector[String], DblpRoute] =
    val at = s"source run ${r.runId.value}"
    val jobs = all.map(_.job).mkString(" or ")
    present(r) match
      case Vector(rt) =>
        val findings = Datasets.flatMap(d => datasetFindings(r, rt, d, at))
        if findings.isEmpty then Right(rt) else Left(findings)
      case Vector() =>
        Left(Vector(s"$at: no supported DBLP extraction route (expected exactly one of $jobs)"))
      case several =>
        val names = several.map(_.job).mkString(", ")
        Left(
          Vector(
            s"$at: more than one DBLP extraction route ($names); expected exactly one of $jobs"
          )
        )

  private def datasetFindings(r: RunDir, rt: DblpRoute, d: String, at: String): Vector[String] =
    r.exports(rt.job, d) match
      case None =>
        Vector(
          s"$at: DBLP route ${rt.job} is incomplete: ${rt.label(d)} is not in the export index " +
            "(no fallback to another route)"
        )
      case Some(e) if e.path != rt.path(d) =>
        Vector(s"$at: ${rt.label(d)} has export path '${e.path}', expected '${rt.path(d)}'")
      case Some(_) => Vector.empty
