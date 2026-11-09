package scholarchain.hadoop.jobs

import scala.compiletime.uninitialized

import org.apache.hadoop.fs.Path
import org.apache.hadoop.io.{LongWritable, NullWritable, Text}
import org.apache.hadoop.mapreduce.{Job, Mapper, Reducer}
import org.apache.hadoop.mapreduce.lib.input.{FileInputFormat, FileSplit, TextInputFormat}
import org.apache.hadoop.mapreduce.lib.output.MultipleOutputs

import scholarchain.core.enums.SourceType
import scholarchain.core.json.Wire
import scholarchain.core.model.{AuthorshipRecord, PublicationTeam, WorkRecord}
import scholarchain.core.validation.FindingCode
import scholarchain.hadoop.io.GroupedKey
import scholarchain.hadoop.pipeline.{CounterName, Dataset, PipelineJob, TaskConf, TaskCounters}

/** J07 PublicationTeamJob: curated WorkRecord lines -> PublicationTeam and AuthorshipRecord.
  *
  *   - input: TextInputFormat over the extract job's `work` dataset (one core JSON line per work);
  *   - map out: key `workId NUL sha256(line)`, value an envelope with the line; an undecodable line
  *     is rejected map-side (SCHEMA_FAILURE);
  *   - partition and group: the work ID;
  *   - reduce: one team per work with authors (none for an authorless work: NO_AUTHORS), the
  *     authorship records in position order; `researcherId` stays empty (no entity resolution).
  */
object PublicationTeamJob:
  def configure(job: Job, works: Path, output: Path, reducers: Int): Unit =
    job.setInputFormatClass(classOf[TextInputFormat])
    FileInputFormat.addInputPath(job, works)
    job.setMapperClass(classOf[PublicationTeamMapper])
    job.setReducerClass(classOf[PublicationTeamReducer])
    JobSupport.configureShuffleAndOutputs(job, PipelineJob.PublicationTeam, output, reducers)

class PublicationTeamMapper extends Mapper[LongWritable, Text, Text, Text]:
  private var tc: TaskConf = uninitialized
  private var out: TaskOutputs = uninitialized
  private var inputPath: String = uninitialized

  override def setup(context: Mapper[LongWritable, Text, Text, Text]#Context): Unit =
    tc = TaskConf.read(context.getConfiguration)
    inputPath = tc.relative(context.getInputSplit.asInstanceOf[FileSplit].getPath)
    out = TaskOutputs(
      PipelineJob.PublicationTeam,
      tc,
      new MultipleOutputs[Text, Text](context),
      TaskCounters(PipelineJob.PublicationTeam, context),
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
    val loc = RawLocation.ofText(inputPath, key.get, None, line, tc.limits.excerptChars)
    Wire.decode[WorkRecord](line) match
      case Left(findings) =>
        out.counters.inc(CounterName.SCHEMA_FAILURE)
        out.reject(loc, None, findings)
      case Right(work) =>
        val k = GroupedKey(work.workId.value, loc.rawSha256)
        context.write(new Text(k), new Text(JobSupport.envelope(loc, line)))

  override def cleanup(context: Mapper[LongWritable, Text, Text, Text]#Context): Unit =
    out.close()

class PublicationTeamReducer extends Reducer[Text, Text, NullWritable, Text]:
  private var tc: TaskConf = uninitialized
  private var out: TaskOutputs = uninitialized

  override def setup(context: Reducer[Text, Text, NullWritable, Text]#Context): Unit =
    tc = TaskConf.read(context.getConfiguration)
    out = TaskOutputs(
      PipelineJob.PublicationTeam,
      tc,
      new MultipleOutputs[NullWritable, Text](context),
      TaskCounters(PipelineJob.PublicationTeam, context),
      SourceType.SCHOLARCHAIN
    )
    out.counters.inc(CounterName.REDUCE_TASKS)

  override def reduce(
      key: Text,
      values: java.lang.Iterable[Text],
      context: Reducer[Text, Text, NullWritable, Text]#Context
  ): Unit =
    val workKey = GroupedKey.group(key.toString)
    val native = Some(JobSupport.nativeId(workKey))
    val it = values.iterator()
    val (items, overflow) = JobSupport.bufferGroup(it, tc.limits.maxDuplicateGroup)
    if overflow || items.map(_.loc.rawSha256).distinct.size > 1 then
      // the extract job emits one line per work ID; anything else is an upstream defect
      out.counters.inc(CounterName.CONFLICT)
      val detail = s"work key '$workKey' occurs with differing lines in the work dataset"
      def rejectOne(e: JobSupport.Envelope): Unit =
        out.reject(e.loc, native, FindingCode.DUPLICATE_SOURCE_RECORD, "workId", detail)
      items.foreach(rejectOne)
      while it.hasNext do rejectOne(JobSupport.readEnvelope(it.next().toString))
    else
      items.headOption.foreach { first =>
        out.counters.inc(CounterName.DUPLICATE, (items.size - 1).toLong)
        Wire.decode[WorkRecord](first.payload) match
          case Left(f)     => out.reject(first.loc, native, f)
          case Right(work) => emit(work)
      }

  private def emit(work: WorkRecord): Unit =
    val prov = work.provenance.copy(step = PipelineJob.PublicationTeam.step)
    out.counters.inc(CounterName.ACCEPTED)
    PublicationTeam.of(work, prov) match
      case None       => out.counters.inc(CounterName.NO_AUTHORS)
      case Some(team) =>
        out.writeRecord(Dataset.Team, team)
        out.counters.inc(CounterName.TEAMS)
        out.counters.teamSize(team.teamSize)
        if team.teamSize > tc.largeTeamThreshold then out.counters.inc(CounterName.LARGE_TEAM)
        AuthorshipRecord.forWork(work, prov).foreach { a =>
          out.writeRecord(Dataset.Authorship, a)
          out.counters.inc(CounterName.AUTHORSHIPS)
        }

  override def cleanup(context: Reducer[Text, Text, NullWritable, Text]#Context): Unit =
    out.close()
