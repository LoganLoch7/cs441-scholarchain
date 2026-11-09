package scholarchain.hadoop.pipeline

import java.nio.file.Path

import scholarchain.core.id.RunId
import scholarchain.core.schema.SchemaVersion

/** The MapReduce jobs of the pipeline. `step` is the provenance step of the records they write.
  * Ingestion jobs run in the ingestion run; the others in the derived run, whose records name the
  * ingestion run in `provenance.inputRunIds`.
  */
enum PipelineJob(val dirName: String, val step: String, val ingestion: Boolean):
  case DblpXmlExtract extends PipelineJob("dblp-xml-extract", "hadoop.dblp-xml-extract", true)
  case DblpSparqlExtract
      extends PipelineJob("dblp-sparql-extract", "hadoop.dblp-sparql-extract", true)
  case SourceNormalize extends PipelineJob("source-normalize", "hadoop.source-normalize", true)
  case PublicationTeam extends PipelineJob("publication-team", "hadoop.publication-team", true)
  case CoauthorPairExpansion
      extends PipelineJob("coauthor-pair-expansion", "hadoop.coauthor-pair-expansion", true)
  case ExactIdentifier extends PipelineJob("exact-identifier", "hadoop.exact-identifier", false)
  case CandidateSignature
      extends PipelineJob("candidate-signature", "hadoop.candidate-signature", false)
  case BlockingLevel1 extends PipelineJob("blocking-level-1", "hadoop.candidate-blocking", false)
  case BlockingLevel2 extends PipelineJob("blocking-level-2", "hadoop.candidate-blocking", false)
  case BlockingLevel3 extends PipelineJob("blocking-level-3", "hadoop.candidate-blocking", false)
  case CandidateJoin extends PipelineJob("candidate-join", "hadoop.candidate-join", false)
  case MemberCoverage extends PipelineJob("member-coverage", "hadoop.member-coverage", false)

object PipelineJob:
  val BlockingLevels: Vector[PipelineJob] = Vector(BlockingLevel1, BlockingLevel2, BlockingLevel3)

  /** The blocking pass of key level `level` (1 to 3). */
  def blocking(level: Int): PipelineJob = BlockingLevels(level - 1)

/** Output datasets. `namedOutput` is the MultipleOutputs name (letters and digits only, a Hadoop
  * rule); files are `<job dir>/<dirName>/part-{m,r}-NNNNN`. `internal` datasets are hadoop-only
  * intermediates between jobs (they are still listed, compared and kept).
  */
enum Dataset(
    val namedOutput: String,
    val dirName: String,
    val schemaVersion: String,
    val internal: Boolean
):
  case Work extends Dataset("work", "work", SchemaVersion.Work.value, false)
  case AuthorMention
      extends Dataset("mention", "author-mention", SchemaVersion.AuthorMention.value, false)
  case DblpMetadata
      extends Dataset("metadata", "dblp-work-metadata", SchemaVersion.DblpWorkMetadata.value, false)
  case Reject extends Dataset("reject", "reject", "hadoop-reject-v1", false)
  case Skipped extends Dataset("skipped", "skipped", "hadoop-skip-v1", false)
  case SourceWork
      extends Dataset("sourcework", "source-work", SchemaVersion.SourceWork.value, false)
  case SourcePerson
      extends Dataset("sourceperson", "source-person", SchemaVersion.SourcePerson.value, false)
  case Institution
      extends Dataset("institution", "institution", SchemaVersion.Institution.value, false)
  case Team extends Dataset("team", "publication-team", SchemaVersion.PublicationTeam.value, false)
  case Authorship extends Dataset("authorship", "authorship", SchemaVersion.Authorship.value, false)
  case Pair
      extends Dataset(
        "pair",
        "coauthor-pair-candidate",
        SchemaVersion.CoauthorPairCandidate.value,
        false
      )
  case OversizeTeam extends Dataset("oversize", "oversize-team", "hadoop-oversize-v1", false)
  case Stats extends Dataset("stats", "task-stats", "hadoop-task-stats-v1", true)
  case ExactGroup
      extends Dataset(
        "exactgroup",
        "exact-identifier-group",
        SchemaVersion.ExactIdentifierGroup.value,
        false
      )
  case ExactGroupStatsData
      extends Dataset("exactgroupstats", "exact-group-stats", "hadoop-exact-group-stats-v1", true)
  case Signature
      extends Dataset(
        "signature",
        "candidate-signature",
        SchemaVersion.CandidateSignature.value,
        false
      )
  case Exclusion
      extends Dataset(
        "exclusion",
        "blocking-exclusion",
        SchemaVersion.BlockingExclusion.value,
        false
      )
  case Block extends Dataset("block", "candidate-block", SchemaVersion.CandidateBlock.value, false)

  /** One line per member of every block; see JOBS.md "Block members". */
  case BlockMember
      extends Dataset(
        "blockmember",
        "candidate-block-member",
        SchemaVersion.CandidateBlockMember.value,
        false
      )
  case Fallback extends Dataset("fallback", "fallback-member", "hadoop-fallback-member-v1", true)
  case Occurrence
      extends Dataset("occurrence", "pair-occurrence", "hadoop-pair-occurrence-v1", true)
  case BlockStatsData extends Dataset("blockstats", "block-stats", "hadoop-block-stats-v2", true)
  case Candidate
      extends Dataset("candidate", "match-candidate", SchemaVersion.MatchCandidate.value, false)
  case Uncovered
      extends Dataset(
        "uncovered",
        "member-without-candidates",
        "hadoop-member-without-candidates-v1",
        false
      )

  /** MultipleOutputs base output path. */
  def base: String = s"$dirName/part"

object Dataset:
  /** Datasets written by each job. */
  def of(job: PipelineJob): Vector[Dataset] = job match
    case PipelineJob.DblpXmlExtract | PipelineJob.DblpSparqlExtract =>
      Vector(Work, AuthorMention, DblpMetadata, Reject, Skipped)
    case PipelineJob.SourceNormalize       => Vector(SourceWork, SourcePerson, Institution, Reject)
    case PipelineJob.PublicationTeam       => Vector(Team, Authorship, Reject)
    case PipelineJob.CoauthorPairExpansion => Vector(Pair, OversizeTeam, Reject, Stats)
    case PipelineJob.ExactIdentifier       => Vector(ExactGroup, ExactGroupStatsData, Reject)
    case PipelineJob.CandidateSignature    => Vector(Signature, Exclusion, Reject)
    case PipelineJob.BlockingLevel1 | PipelineJob.BlockingLevel2 | PipelineJob.BlockingLevel3 =>
      Vector(Block, BlockMember, Fallback, Occurrence, BlockStatsData, Reject)
    case PipelineJob.CandidateJoin  => Vector(Candidate, Reject)
    case PipelineJob.MemberCoverage => Vector(Uncovered)

/** Run directory layout (idempotent paths containing the dataset snapshot and the run ID):
  * {{{
  * <outputRoot>/snapshot=<snapshot>/run=<runId>/
  *   _manifest/run-manifest.json      written first, create-only
  *   _scratch/                        hadoop.tmp.dir, staging and local dirs of this run
  *   jobs/<job>/<dataset>/part-*      job outputs (Spark reads the dataset directories)
  *   report/run-report.json           written last, create-only
  *   _export/datasets.json            dataset index for Spark, create-only
  * }}}
  * A run directory that already exists is refused; nothing is ever overwritten or deleted.
  */
final case class OutputLayout(outputRoot: Path, snapshot: String, runId: RunId):
  def runRoot: Path = outputRoot.resolve(s"snapshot=$snapshot").resolve(s"run=${runId.value}")
  def manifestFile: Path = runRoot.resolve("_manifest").resolve("run-manifest.json")
  def scratchDir: Path = runRoot.resolve("_scratch")
  def jobDir(job: PipelineJob): Path = runRoot.resolve("jobs").resolve(job.dirName)
  def datasetDir(job: PipelineJob, ds: Dataset): Path = jobDir(job).resolve(ds.dirName)
  def reportFile: Path = runRoot.resolve("report").resolve("run-report.json")
  def exportIndexFile: Path = runRoot.resolve("_export").resolve("datasets.json")

object OutputLayout:
  private val PathLabel = "[0-9A-Za-z][0-9A-Za-z._-]{0,63}".r

  /** Snapshot labels used in paths: a core provenance label without ':' (Hadoop paths treat ':' as
    * a URI scheme separator).
    */
  def checkSnapshot(s: String): Either[String, String] =
    if PathLabel.matches(s) then Right(s)
    else Left(s"snapshot label '$s' must match [0-9A-Za-z][0-9A-Za-z._-]{0,63}")
