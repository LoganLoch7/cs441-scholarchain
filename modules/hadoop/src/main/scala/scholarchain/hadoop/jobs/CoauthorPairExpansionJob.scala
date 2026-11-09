package scholarchain.hadoop.jobs

import scala.compiletime.uninitialized

import org.apache.hadoop.fs.Path
import org.apache.hadoop.io.{LongWritable, NullWritable, Text}
import org.apache.hadoop.mapreduce.{Job, Mapper, Reducer}
import org.apache.hadoop.mapreduce.lib.input.{FileInputFormat, FileSplit, TextInputFormat}
import org.apache.hadoop.mapreduce.lib.output.MultipleOutputs

import scholarchain.core.enums.SourceType
import scholarchain.core.json.Wire
import scholarchain.core.model.PublicationTeam
import scholarchain.hadoop.format.{HadoopOversize, TaskStats}
import scholarchain.hadoop.io.GroupedKey
import scholarchain.hadoop.pairs.PairExpansion
import scholarchain.hadoop.pipeline.{CounterName, Dataset, PipelineJob, TaskConf, TaskCounters}

/** J08 CoauthorPairExpansionJob: PublicationTeam lines -> CoauthorPairCandidate.
  *
  *   - input: TextInputFormat over the `publication-team` dataset;
  *   - map out: for each team that core `PairRules.pairExpansionAllowed` admits (configuration
  *     `ingestion.maxPairExpansionTeamSize`), the n(n-1)/2 pairs with key `workId NUL positionA(6)
  *     NUL positionB(6)` and the pair line as value; a larger team writes one `hadoop-oversize-v1`
  *     record and no pair at all (OVERSIZE_AUTHOR_TEAM, PAIRS_NOT_EMITTED); each map task writes
  *     one `hadoop-task-stats-v1` line in cleanup;
  *   - partition and group: the work ID only, so all pairs of a work reach one reducer, in order;
  *   - reduce: identity, writing the pairs in key order (EMITTED_PAIR).
  */
object CoauthorPairExpansionJob:
  def configure(job: Job, teams: Path, output: Path, reducers: Int): Unit =
    job.setInputFormatClass(classOf[TextInputFormat])
    FileInputFormat.addInputPath(job, teams)
    job.setMapperClass(classOf[PairExpansionMapper])
    job.setReducerClass(classOf[PairWriteReducer])
    JobSupport.configureShuffleAndOutputs(job, PipelineJob.CoauthorPairExpansion, output, reducers)

class PairExpansionMapper extends Mapper[LongWritable, Text, Text, Text]:
  private var tc: TaskConf = uninitialized
  private var out: TaskOutputs = uninitialized
  private var inputPath: String = uninitialized
  private var stats: TaskStats = TaskStats.Zero

  override def setup(context: Mapper[LongWritable, Text, Text, Text]#Context): Unit =
    tc = TaskConf.read(context.getConfiguration)
    inputPath = tc.relative(context.getInputSplit.asInstanceOf[FileSplit].getPath)
    out = TaskOutputs(
      PipelineJob.CoauthorPairExpansion,
      tc,
      new MultipleOutputs[Text, Text](context),
      TaskCounters(PipelineJob.CoauthorPairExpansion, context),
      SourceType.SCHOLARCHAIN
    )
    out.counters.inc(CounterName.MAP_TASKS)

  override def map(
      key: LongWritable,
      value: Text,
      context: Mapper[LongWritable, Text, Text, Text]#Context
  ): Unit =
    out.counters.inc(CounterName.INPUT)
    val line = value.toString
    Wire.decode[PublicationTeam](line) match
      case Left(findings) =>
        out.counters.inc(CounterName.SCHEMA_FAILURE)
        out.reject(
          RawLocation.ofText(inputPath, key.get, None, line, tc.limits.excerptChars),
          None,
          findings
        )
      case Right(team) => expand(team, context)

  private def expand(
      team: PublicationTeam,
      context: Mapper[LongWritable, Text, Text, Text]#Context
  ): Unit =
    val n = team.teamSize
    out.counters.teamSize(n)
    if n > tc.largeTeamThreshold then out.counters.inc(CounterName.LARGE_TEAM)
    PairExpansion.plan(n, tc.maxPairExpansionTeamSize) match
      case PairExpansion.Plan.Oversize(size, wouldEmit) =>
        out.counters.inc(CounterName.OVERSIZE_AUTHOR_TEAM)
        out.counters.inc(CounterName.PAIRS_NOT_EMITTED, wouldEmit)
        out.writeRecord(
          Dataset.OversizeTeam,
          HadoopOversize(
            kind = HadoopOversize.AuthorTeam,
            step = PipelineJob.CoauthorPairExpansion.step,
            snapshot = tc.snapshot,
            subjectId = team.workId.value,
            size = size.toLong,
            limit = tc.maxPairExpansionTeamSize.toLong,
            wouldEmit = wouldEmit,
            emitted = 0L,
            sampleMemberIds =
              team.memberMentionIds.take(tc.limits.oversizeSampleMembers).map(_.value),
            runId = tc.runId
          )
        )
        stats = TaskStats.merge(stats, TaskStats(1, n.toLong, 0, n.toLong, 0))
      case PairExpansion.Plan.Expand(count) =>
        PairExpansion.pairs(team, PipelineJob.CoauthorPairExpansion.step).foreach { p =>
          val k = GroupedKey(
            team.workId.value,
            GroupedKey.padded(p.positionA.toLong, 6),
            GroupedKey.padded(p.positionB.toLong, 6)
          )
          context.write(new Text(k), new Text(out.encode(p)))
        }
        stats = TaskStats.merge(stats, TaskStats(1, n.toLong, count, 0, count))

  override def cleanup(context: Mapper[LongWritable, Text, Text, Text]#Context): Unit =
    out.writeRecord(Dataset.Stats, stats)
    out.close()

class PairWriteReducer extends Reducer[Text, Text, NullWritable, Text]:
  private var out: TaskOutputs = uninitialized

  override def setup(context: Reducer[Text, Text, NullWritable, Text]#Context): Unit =
    val tc = TaskConf.read(context.getConfiguration)
    out = TaskOutputs(
      PipelineJob.CoauthorPairExpansion,
      tc,
      new MultipleOutputs[NullWritable, Text](context),
      TaskCounters(PipelineJob.CoauthorPairExpansion, context),
      SourceType.SCHOLARCHAIN
    )
    out.counters.inc(CounterName.REDUCE_TASKS)

  override def reduce(
      key: Text,
      values: java.lang.Iterable[Text],
      context: Reducer[Text, Text, NullWritable, Text]#Context
  ): Unit =
    val it = values.iterator()
    while it.hasNext do
      out.write(Dataset.Pair, it.next().toString)
      out.counters.inc(CounterName.EMITTED_PAIR)

  override def cleanup(context: Reducer[Text, Text, NullWritable, Text]#Context): Unit =
    out.close()
