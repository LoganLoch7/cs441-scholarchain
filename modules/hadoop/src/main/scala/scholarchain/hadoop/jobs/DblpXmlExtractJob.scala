package scholarchain.hadoop.jobs

import java.nio.charset.Charset

import scala.compiletime.uninitialized

import org.apache.hadoop.fs.Path
import org.apache.hadoop.io.{LongWritable, NullWritable, Text}
import org.apache.hadoop.mapreduce.{Job, Mapper, Reducer}
import org.apache.hadoop.mapreduce.lib.input.{FileInputFormat, FileSplit}
import org.apache.hadoop.mapreduce.lib.output.MultipleOutputs

import scholarchain.core.enums.SourceType
import scholarchain.core.json.Wire
import scholarchain.core.model.WorkRecord
import scholarchain.core.validation.{FindingCode, YearPolicy}
import scholarchain.hadoop.dblp.{DblpNormalizer, DblpRawRecord, DblpXml, EntityTable}
import scholarchain.hadoop.dblp.NormalizeContext
import scholarchain.hadoop.format.{Excerpt, HadoopSkip}
import scholarchain.hadoop.io.{ChunkKind, DblpChunk, DblpRecordInputFormat, GroupedKey}
import scholarchain.hadoop.pipeline.{CounterName, Dataset, PipelineJob, TaskConf, TaskCounters}

/** J01 DblpXmlExtractJob: DBLP XML -> core WorkRecord, AuthorMention and DblpWorkMetadata (+
  * rejects, skips).
  *
  *   - input: [[DblpRecordInputFormat]] (LongWritable offset, DblpChunk), split on record starts;
  *   - map out: key `workId NUL rawSha256 NUL inputPath NUL offset(19 digits)`, value an envelope
  *     with the WorkRecord line, the metadata line and the raw location; rejects and skips are
  *     written map-side;
  *   - partition and group: the work ID (logical group key) only;
  *   - reduce: one distinct record per work ID -> work + mentions + metadata; identical copies ->
  *     one work and DUPLICATE; differing copies -> every copy rejected (DUPLICATE_SOURCE_RECORD)
  *     and CONFLICT.
  */
object DblpXmlExtractJob:
  /** `inputs`: one or more XML files (each with its own prolog, read by its own record reader). */
  def configure(job: Job, inputs: Vector[Path], output: Path, reducers: Int): Unit =
    require(inputs.nonEmpty, "at least one dblp XML file")
    job.setInputFormatClass(classOf[DblpRecordInputFormat])
    inputs.foreach(p => FileInputFormat.addInputPath(job, p))
    job.setMapperClass(classOf[DblpXmlMapper])
    job.setReducerClass(classOf[DblpWorkReducer])
    JobSupport.configureShuffleAndOutputs(job, PipelineJob.DblpXmlExtract, output, reducers)

  /** Loads and verifies the pinned entity table named by the task configuration. */
  def loadEntityTable(tc: TaskConf, conf: org.apache.hadoop.conf.Configuration): EntityTable =
    (tc.entityTablePath, tc.entityTableSha256) match
      case (Some(p), Some(sha)) =>
        val path = new Path(p)
        val fs = path.getFileSystem(conf)
        val in = fs.open(path)
        val bytes =
          try in.readNBytes(tc.limits.maxDtdBytes + 1)
          finally in.close()
        EntityTable
          .load(bytes, sha, tc.limits.maxDtdBytes, tc.limits.maxDtdEntities)
          .fold(e => throw IllegalStateException(s"entity table $p: $e"), identity)
      case (None, None) => EntityTable.Empty
      case _ => throw IllegalStateException("entity table path and SHA-256 must be given together")

  def normalizeContext(job: PipelineJob, tc: TaskConf): NormalizeContext =
    NormalizeContext(
      snapshot = tc.snapshot,
      step = job.step,
      stepVersion = tc.stepVersion,
      runId = tc.runId,
      yearPolicy = YearPolicy(tc.minYear, tc.snapshotYear + 1),
      largeTeamThreshold = tc.largeTeamThreshold
    )

  /** Work and metadata lines of a raw record, or REJECT findings. */
  def normalize(
      raw: DblpRawRecord,
      ctx: NormalizeContext,
      out: TaskOutputs
  ): Either[Vector[scholarchain.core.validation.ValidationFinding], (String, String)] =
    for
      work <- DblpNormalizer.toWork(raw, ctx)
      meta <- DblpNormalizer.metadata(raw, work)
    yield (out.encode(work), out.encode(meta))

class DblpXmlMapper extends Mapper[LongWritable, DblpChunk, Text, Text]:
  private var tc: TaskConf = uninitialized
  private var out: TaskOutputs = uninitialized
  private var table: EntityTable = uninitialized
  private var factory: javax.xml.stream.XMLInputFactory = uninitialized
  private var charset: Charset = uninitialized
  private var inputPath: String = uninitialized
  private var ctxN: NormalizeContext = uninitialized

  override def setup(context: Mapper[LongWritable, DblpChunk, Text, Text]#Context): Unit =
    val conf = context.getConfiguration
    tc = TaskConf.read(conf)
    charset = tc.charset.getOrElse(throw IllegalStateException("DBLP charset not configured"))
    table = DblpXmlExtractJob.loadEntityTable(tc, conf)
    factory = DblpXml.factory()
    inputPath = tc.relative(context.getInputSplit.asInstanceOf[FileSplit].getPath)
    ctxN = DblpXmlExtractJob.normalizeContext(PipelineJob.DblpXmlExtract, tc)
    out = TaskOutputs(
      PipelineJob.DblpXmlExtract,
      tc,
      new MultipleOutputs[Text, Text](context),
      TaskCounters(PipelineJob.DblpXmlExtract, context),
      SourceType.DBLP
    )
    out.counters.inc(CounterName.MAP_TASKS)

  override def map(
      key: LongWritable,
      value: DblpChunk,
      context: Mapper[LongWritable, DblpChunk, Text, Text]#Context
  ): Unit =
    val c = value.chunk
    out.counters.inc(CounterName.INPUT)
    val loc = RawLocation(
      inputPath,
      key.get,
      None,
      c.sha256,
      c.length,
      Excerpt.of(c.bytes, charset, tc.limits.excerptChars)
    )
    c.kind match
      case ChunkKind.Record    => record(c.bytes, loc, context)
      case ChunkKind.Truncated =>
        out.counters.inc(CounterName.TRUNCATED_RECORD)
        out.reject(
          loc,
          None,
          FindingCode.UNPARSEABLE_RECORD,
          "$",
          s"<${c.name}> record has no end tag"
        )
      case ChunkKind.Oversize =>
        out.counters.inc(CounterName.RECORD_TOO_LARGE)
        out.reject(
          loc,
          None,
          FindingCode.RECORD_TOO_LARGE,
          "$",
          s"<${c.name}> record of ${c.length} bytes exceeds maxRecordBytes ${tc.limits.maxRecordBytes}"
        )
      case ChunkKind.Gap =>
        out.counters.inc(CounterName.GAP_REJECTED)
        out.reject(
          loc,
          None,
          FindingCode.UNPARSEABLE_RECORD,
          "$",
          "unexpected content between records"
        )

  private def record(
      bytes: Array[Byte],
      loc: RawLocation,
      context: Mapper[LongWritable, DblpChunk, Text, Text]#Context
  ): Unit =
    DblpXml.parseRecord(bytes, charset, table, factory) match
      case Left(err)  => out.reject(loc, None, FindingCode.UNPARSEABLE_RECORD, "$", err)
      case Right(raw) =>
        if !tc.recordTypes.contains(raw.recordType) then
          out.counters.inc(CounterName.SKIPPED_TYPE)
          out.writeRecord(
            Dataset.Skipped,
            HadoopSkip(
              PipelineJob.DblpXmlExtract.step,
              tc.snapshot,
              loc.inputPath,
              loc.byteOffset,
              raw.recordType,
              raw.key,
              loc.rawSha256,
              tc.runId
            )
          )
        else
          DblpXmlExtractJob.normalize(raw, ctxN, out) match
            case Left(findings)              => out.reject(loc, raw.key, findings)
            case Right((workLine, metaLine)) =>
              val workId = raw.key.map(k => s"dblp:$k").getOrElse("")
              val k = GroupedKey(
                workId,
                loc.rawSha256,
                loc.inputPath,
                GroupedKey.padded(loc.byteOffset, 19)
              )
              context.write(
                new Text(k),
                new Text(JobSupport.envelope(loc, workLine, "meta" -> metaLine))
              )

  override def cleanup(context: Mapper[LongWritable, DblpChunk, Text, Text]#Context): Unit =
    out.close()

/** Shared J01 reducer (XML path): de-duplicates work records by work ID. */
class DblpWorkReducer extends Reducer[Text, Text, NullWritable, Text]:
  private var tc: TaskConf = uninitialized
  private var out: TaskOutputs = uninitialized

  override def setup(context: Reducer[Text, Text, NullWritable, Text]#Context): Unit =
    tc = TaskConf.read(context.getConfiguration)
    out = TaskOutputs(
      PipelineJob.DblpXmlExtract,
      tc,
      new MultipleOutputs[NullWritable, Text](context),
      TaskCounters(PipelineJob.DblpXmlExtract, context),
      SourceType.DBLP
    )
    out.counters.inc(CounterName.REDUCE_TASKS)

  override def reduce(
      key: Text,
      values: java.lang.Iterable[Text],
      context: Reducer[Text, Text, NullWritable, Text]#Context
  ): Unit =
    WorkGroups.reduce(GroupedKey.group(key.toString), values, out, tc.limits.maxDuplicateGroup)

  override def cleanup(context: Reducer[Text, Text, NullWritable, Text]#Context): Unit =
    out.close()

/** De-duplication of one work-ID group whose values are envelopes of WorkRecord lines (with the
  * metadata line in field `meta`), sorted by raw SHA-256 (secondary sort). Bounded: at most
  * `maxGroup` envelopes are buffered; a larger group is a conflict and every member is rejected
  * (streaming), never partially accepted.
  */
object WorkGroups:
  def reduce(
      workKey: String,
      values: java.lang.Iterable[Text],
      out: TaskOutputs,
      maxGroup: Int
  ): Unit =
    val it = values.iterator()
    val (items, overflow) = JobSupport.bufferGroup(it, maxGroup)
    val distinct = items.map(_.loc.rawSha256).distinct.size
    if overflow || distinct > 1 then
      out.counters.inc(CounterName.CONFLICT)
      val detail =
        if overflow then s"more than $maxGroup records share work key '$workKey'"
        else s"$distinct differing records share work key '$workKey'"
      def rejectOne(e: JobSupport.Envelope): Unit =
        val native = Some(JobSupport.nativeId(workKey))
        out.reject(e.loc, native, FindingCode.DUPLICATE_SOURCE_RECORD, "workId", detail)
      items.foreach(rejectOne)
      while it.hasNext do rejectOne(JobSupport.readEnvelope(it.next().toString))
    else
      items.headOption.foreach { first =>
        out.counters.inc(CounterName.DUPLICATE, (items.size - 1).toLong)
        Wire.decode[WorkRecord](first.payload) match
          case Left(f) =>
            throw IllegalStateException(s"work line failed to decode in the reducer: ${f.mkString}")
          case Right(work) =>
            out.write(Dataset.Work, first.payload)
            first.fields.get("meta").foreach { m =>
              out.write(Dataset.DblpMetadata, m)
              out.counters.inc(CounterName.METADATA)
            }
            work.authors.foreach(m => out.writeRecord(Dataset.AuthorMention, m))
            out.annotated(work.findings)
            out.counters.inc(CounterName.ACCEPTED)
            out.counters.inc(CounterName.MENTIONS, work.authors.size.toLong)
      }
