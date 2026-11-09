package scholarchain.hadoop.jobs

import scala.compiletime.uninitialized

import org.apache.hadoop.io.{LongWritable, NullWritable, Text}
import org.apache.hadoop.mapreduce.{Mapper, Reducer}
import org.apache.hadoop.mapreduce.lib.input.FileSplit
import org.apache.hadoop.mapreduce.lib.output.MultipleOutputs

import scholarchain.core.enums.SourceType
import scholarchain.hadoop.pipeline.{CounterName, PipelineJob, TaskConf, TaskCounters}

/** Base mapper of the derived jobs: reads core JSON lines of one or more curated datasets
  * (TextInputFormat), decodes each by its schemaVersion and hands it to [[mapRecord]]; an
  * undecodable line is rejected (SCHEMA_FAILURE) with its run-relative path and byte offset.
  */
abstract class CuratedLineMapper(job: PipelineJob) extends Mapper[LongWritable, Text, Text, Text]:
  protected var tc: TaskConf = uninitialized
  protected var out: TaskOutputs = uninitialized
  private var inputPath: String = uninitialized

  override def setup(context: Mapper[LongWritable, Text, Text, Text]#Context): Unit =
    tc = TaskConf.read(context.getConfiguration)
    inputPath = tc.relative(context.getInputSplit.asInstanceOf[FileSplit].getPath)
    out = TaskOutputs(
      job,
      tc,
      new MultipleOutputs[Text, Text](context),
      TaskCounters(job, context),
      SourceType.SCHOLARCHAIN
    )
    out.counters.inc(CounterName.MAP_TASKS)

  protected def mapRecord(
      record: CuratedRecord,
      loc: RawLocation,
      line: String,
      context: Mapper[LongWritable, Text, Text, Text]#Context
  ): Unit

  override def map(
      key: LongWritable,
      value: Text,
      context: Mapper[LongWritable, Text, Text, Text]#Context
  ): Unit =
    out.counters.inc(CounterName.INPUT)
    val line = value.toString
    val loc = RawLocation.ofText(inputPath, key.get, None, line, tc.limits.excerptChars)
    Curated.decode(line) match
      case Left(findings) =>
        out.counters.inc(CounterName.SCHEMA_FAILURE)
        out.reject(loc, None, findings)
      case Right(record) => mapRecord(record, loc, line, context)

  /** Hook before the outputs close (for per-task side outputs). */
  protected def finishing(): Unit = ()

  override def cleanup(context: Mapper[LongWritable, Text, Text, Text]#Context): Unit =
    finishing()
    out.close()

/** Base reducer of the derived jobs (outputs through MultipleOutputs only). */
abstract class DerivedReducer(job: PipelineJob) extends Reducer[Text, Text, NullWritable, Text]:
  protected var tc: TaskConf = uninitialized
  protected var out: TaskOutputs = uninitialized

  override def setup(context: Reducer[Text, Text, NullWritable, Text]#Context): Unit =
    tc = TaskConf.read(context.getConfiguration)
    out = TaskOutputs(
      job,
      tc,
      new MultipleOutputs[NullWritable, Text](context),
      TaskCounters(job, context),
      SourceType.SCHOLARCHAIN
    )
    out.counters.inc(CounterName.REDUCE_TASKS)

  /** Hook before the outputs close (for per-task side outputs). */
  protected def finishing(): Unit = ()

  override def cleanup(context: Reducer[Text, Text, NullWritable, Text]#Context): Unit =
    finishing()
    out.close()
