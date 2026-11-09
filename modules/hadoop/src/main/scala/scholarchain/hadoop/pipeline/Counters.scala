package scholarchain.hadoop.pipeline

import org.apache.hadoop.mapreduce.TaskAttemptContext

import scholarchain.core.validation.FindingCode

/** Fixed counter names (stable strings; JOBS.md lists which job increments which). Each job uses
  * the group `scholarchain.<job>` for these, `scholarchain.<job>.reject` for one counter per core
  * FindingCode of its rejects, and the blocking-v1 parameterised names of [[BlockingCounters]].
  */
enum CounterName:
  /** Items read by the mapper (chunks, bindings, lines). */
  case INPUT
  case ACCEPTED
  case REJECTED
  case DUPLICATE
  case CONFLICT
  case OVERSIZE_BLOCK
  case OVERSIZE_AUTHOR_TEAM
  case EMITTED_PAIR
  case MISSING_KEY
  case SCHEMA_FAILURE
  case SKIPPED_TYPE
  case LARGE_TEAM
  case NO_AUTHORS
  case PAIRS_NOT_EMITTED
  case RECORD_TOO_LARGE
  case TRUNCATED_RECORD
  case GAP_REJECTED
  case MENTIONS
  case TEAMS
  case AUTHORSHIPS
  case ORPHAN_AUTHORSHIP
  case METADATA
  case SOURCE_WORKS
  case SOURCE_PERSONS
  case INSTITUTIONS
  case IDENTIFIER_OCCURRENCES
  case IDENTIFIER_GROUPS
  case IDENTIFIER_GROUP_LARGE
  case IDENTIFIER_GROUP_MEMBERS
  case SIGNATURES
  case BLOCKS
  case BLOCK_SINGLETON
  case BLOCK_OVERSIZE_UNRESOLVED
  case BLOCK_MEMBERS_WRITTEN
  case DEGENERATE_COAUTHOR_CONTEXT
  case PAIR_INELIGIBLE
  case PAIR_SAME_WORK
  case PAIR_COVERED_BY_ID_GROUP
  case PAIR_OCCURRENCES
  case PAIR_EMITTED
  case PAIR_DUPLICATE_MERGED
  case MEMBER_WITHOUT_CANDIDATES

  /** Incremented once in every map / reduce task's setup (task-count evidence that does not rely on
    * Hadoop's JobCounter group, whose population by LocalJobRunner is not relied upon).
    */
  case MAP_TASKS
  case REDUCE_TASKS

/** The parameterised blocking-v1 counter names of the entity-resolution specification, section 3.
  */
object BlockingCounters:
  def keysEmitted(kind: String): String = s"BLOCK_KEYS_EMITTED.$kind"
  def oversize(level: Int): String = s"BLOCK_OVERSIZE.$level"
  def degenerateName(reason: String): String = s"DEGENERATE_NAME.$reason"
  def degenerateTitle(reason: String): String = s"DEGENERATE_TITLE.$reason"
  def groupStatus(status: String): String = s"GROUP_STATUS.$status"
  def blockStatus(status: String): String = s"BLOCK_STATUS.$status"

object Counters:
  val Prefix = "scholarchain."

  def group(job: PipelineJob): String = Prefix + job.dirName
  def rejectGroup(job: PipelineJob): String = Prefix + job.dirName + ".reject"
  def teamSizeGroup(job: PipelineJob): String = Prefix + job.dirName + ".team-size"
  def annotateGroup(job: PipelineJob): String = Prefix + job.dirName + ".annotate"

  /** Team-size histogram bucket names (inclusive bounds). */
  def teamSizeBucket(n: Int): String =
    if n <= 0 then "0"
    else if n == 1 then "1"
    else if n == 2 then "2"
    else if n <= 5 then "3-5"
    else if n <= 10 then "6-10"
    else if n <= 50 then "11-50"
    else if n <= 500 then "51-500"
    else ">500"

/** Increments the counters of one job from inside a task. */
final class TaskCounters(job: PipelineJob, ctx: TaskAttemptContext):
  def inc(name: CounterName, n: Long = 1L): Unit = incName(name.toString, n)

  /** A parameterised counter in the job's group (see [[BlockingCounters]]). */
  def incName(name: String, n: Long = 1L): Unit =
    if n != 0 then ctx.getCounter(Counters.group(job), name).increment(n)

  def reject(codes: Iterable[FindingCode]): Unit =
    inc(CounterName.REJECTED)
    codes.toVector.distinct.foreach(c =>
      ctx.getCounter(Counters.rejectGroup(job), c.toString).increment(1)
    )

  /** ANNOTATE findings of accepted records, one counter per core code (for example
    * DBLP_PID_MALFORMED, DOI_MALFORMED, ORCID_MALFORMED) in `scholarchain.<job>.annotate`.
    */
  def annotate(codes: Iterable[FindingCode]): Unit =
    codes.foreach(c => ctx.getCounter(Counters.annotateGroup(job), c.toString).increment(1))

  def teamSize(n: Int): Unit =
    ctx.getCounter(Counters.teamSizeGroup(job), Counters.teamSizeBucket(n)).increment(1)
