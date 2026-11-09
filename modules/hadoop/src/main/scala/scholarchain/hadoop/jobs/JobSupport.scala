package scholarchain.hadoop.jobs

import java.nio.charset.StandardCharsets.UTF_8

import org.apache.hadoop.fs.Path
import org.apache.hadoop.io.{NullWritable, Text}
import org.apache.hadoop.mapreduce.Job
import org.apache.hadoop.mapreduce.lib.output.{FileOutputFormat, LazyOutputFormat}
import org.apache.hadoop.mapreduce.lib.output.{MultipleOutputs, TextOutputFormat}

import scholarchain.core.enums.SourceType
import scholarchain.core.id.Hashing
import scholarchain.core.json.{RecordCodec, Wire}
import scholarchain.core.provenance.Provenance
import scholarchain.core.validation.{Disposition, FindingCode, ValidationFinding}
import scholarchain.hadoop.format.{Excerpt, HadoopReject}
import scholarchain.hadoop.io.{GroupPrefixComparator, StableHashPartitioner}
import scholarchain.hadoop.pipeline.{CounterName, Dataset, PipelineJob, TaskConf, TaskCounters}

/** Where a rejected item came from. */
final case class RawLocation(
    inputPath: String,
    byteOffset: Long,
    locator: Option[String],
    rawSha256: String,
    rawLength: Long,
    excerpt: String
)

object RawLocation:
  def ofText(
      inputPath: String,
      byteOffset: Long,
      locator: Option[String],
      text: String,
      max: Int
  ): RawLocation =
    val bytes = text.getBytes(UTF_8)
    RawLocation(
      inputPath,
      byteOffset,
      locator,
      Hashing.sha256Hex(bytes),
      bytes.length.toLong,
      Excerpt.cut(text, max)
    )

/** Writes datasets and rejects of one task through MultipleOutputs and keeps counters in step. */
final class TaskOutputs(
    job: PipelineJob,
    tc: TaskConf,
    mos: MultipleOutputs[?, ?],
    val counters: TaskCounters,
    sourceType: SourceType
):
  def write(ds: Dataset, line: String): Unit =
    mos.write(ds.namedOutput, NullWritable.get(), new Text(line), ds.base)

  /** Encodes through the core (or hadoop-format) codec; an encoding failure is a bug, not data. */
  def encode[T](value: T)(using RecordCodec[T]): String =
    Wire.encode(value) match
      case Right(line) => line
      case Left(f)     =>
        throw IllegalStateException(
          s"${job.dirName}: produced an invalid record: ${f.mkString("; ")}"
        )

  def writeRecord[T](ds: Dataset, value: T)(using RecordCodec[T]): Unit = write(ds, encode(value))

  /** Counts the ANNOTATE findings of an accepted record. */
  def annotated(findings: Vector[ValidationFinding]): Unit =
    counters.annotate(findings.filter(_.disposition == Disposition.ANNOTATE).map(_.code))

  def reject(
      loc: RawLocation,
      nativeId: Option[String],
      findings: Vector[ValidationFinding]
  ): Unit =
    val r = HadoopReject.of(
      step = job.step,
      stepVersion = tc.stepVersion,
      sourceType = sourceType,
      nativeId = nativeId,
      snapshot = tc.snapshot,
      charset = tc.charset.map(_.name),
      inputPath = loc.inputPath,
      byteOffset = loc.byteOffset,
      locator = loc.locator,
      rawSha256 = loc.rawSha256,
      rawLength = loc.rawLength,
      rawExcerpt = loc.excerpt,
      findings = findings,
      runId = tc.runId
    )
    writeRecord(Dataset.Reject, r)
    counters.reject(findings.map(_.code))
    if findings.exists(_.code == FindingCode.MISSING_SOURCE_ID) then
      counters.inc(CounterName.MISSING_KEY)

  def reject(
      loc: RawLocation,
      nativeId: Option[String],
      code: FindingCode,
      field: String,
      detail: String
  ): Unit =
    reject(loc, nativeId, Vector(ValidationFinding.of(code, field, detail)))

  def close(): Unit = mos.close()

object JobSupport:
  /** Common job wiring: Text/Text shuffle with the stable group partitioner and the matching
    * grouping comparator, NullWritable/Text outputs, lazy main output (all data goes to named
    * outputs) and one named output per dataset of the job.
    */
  def configureShuffleAndOutputs(
      job: Job,
      pipelineJob: PipelineJob,
      output: Path,
      reducers: Int
  ): Unit =
    job.setMapOutputKeyClass(classOf[Text])
    job.setMapOutputValueClass(classOf[Text])
    job.setPartitionerClass(classOf[StableHashPartitioner])
    job.setGroupingComparatorClass(classOf[GroupPrefixComparator])
    job.setNumReduceTasks(reducers)
    job.setOutputKeyClass(classOf[NullWritable])
    job.setOutputValueClass(classOf[Text])
    LazyOutputFormat.setOutputFormatClass(job, classOf[TextOutputFormat[NullWritable, Text]])
    FileOutputFormat.setOutputPath(job, output)
    Dataset
      .of(pipelineJob)
      .foreach(ds =>
        MultipleOutputs.addNamedOutput(
          job,
          ds.namedOutput,
          classOf[TextOutputFormat[NullWritable, Text]],
          classOf[NullWritable],
          classOf[Text]
        )
      )

  /** Provenance of a record derived from earlier runs' outputs (sourceType SCHOLARCHAIN): it names
    * those runs in `inputRunIds` (core requires them, and a run is never its own input).
    */
  def derivedProvenance(job: PipelineJob, tc: TaskConf): Provenance =
    Provenance(
      sourceType = SourceType.SCHOLARCHAIN,
      inputRunIds = tc.inputRunIds,
      step = job.step,
      stepVersion = tc.stepVersion,
      runId = tc.runId
    )

  /** The native source identifier AS GIVEN inside a `<namespace>:<native ID>` record ID (WorkId,
    * SourceRecordId), as required for `HadoopReject.nativeId`: `dblp:m/13` -> `m/13`.
    */
  def nativeId(recordId: String): String =
    val i = recordId.indexOf(':')
    if i < 0 then recordId else recordId.substring(i + 1)

  /** A small JSON envelope carrying a record and its raw location through the shuffle. */
  def envelope(loc: RawLocation, payload: String, extra: (String, String)*): String =
    val o = ujson.Obj(
      "path" -> ujson.Str(loc.inputPath),
      "offset" -> ujson.Str(loc.byteOffset.toString),
      "sha" -> ujson.Str(loc.rawSha256),
      "length" -> ujson.Str(loc.rawLength.toString),
      "excerpt" -> ujson.Str(loc.excerpt),
      "payload" -> ujson.Str(payload)
    )
    loc.locator.foreach(l => o("locator") = ujson.Str(l))
    extra.foreach((k, v) => o(k) = ujson.Str(v))
    ujson.write(o)

  final case class Envelope(loc: RawLocation, payload: String, fields: Map[String, String])

  def readEnvelope(s: String): Envelope =
    val o = ujson.read(s).obj
    def str(k: String): String = o(k).str
    val loc = RawLocation(
      str("path"),
      str("offset").toLong,
      o.get("locator").map(_.str),
      str("sha"),
      str("length").toLong,
      str("excerpt")
    )
    Envelope(
      loc,
      str("payload"),
      o.iterator.map((k, v) => k -> v.strOpt.getOrElse(ujson.write(v))).toMap
    )

  /** Reads at most `max` envelopes of a reducer group; the flag tells whether more remained (the
    * iterator is left positioned on them, so the caller can stream the rest).
    */
  def bufferGroup(
      it: java.util.Iterator[Text],
      max: Int
  ): (Vector[Envelope], Boolean) =
    val b = Vector.newBuilder[Envelope]
    var n = 0
    while it.hasNext && n < max do
      b += readEnvelope(it.next().toString)
      n += 1
    (b.result(), it.hasNext)
