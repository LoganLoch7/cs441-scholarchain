package scholarchain.hadoop.jobs

import java.nio.charset.StandardCharsets.UTF_8

import scala.compiletime.uninitialized
import scala.util.Try

import org.apache.hadoop.fs.Path
import org.apache.hadoop.io.{BytesWritable, NullWritable, Text}
import org.apache.hadoop.mapreduce.{Job, Mapper, Reducer}
import org.apache.hadoop.mapreduce.lib.input.MultipleInputs
import org.apache.hadoop.mapreduce.lib.output.MultipleOutputs

import scholarchain.core.enums.SourceType
import scholarchain.core.id.Hashing
import scholarchain.core.validation.{FindingCode, ValidationFinding, YearPolicy}
import scholarchain.hadoop.dblp.DblpXml
import scholarchain.hadoop.format.Excerpt
import scholarchain.hadoop.io.{GroupedKey, JsonEnvelopeInputFormat}
import scholarchain.hadoop.pipeline.{CounterName, Dataset, PipelineJob, TaskConf, TaskCounters}
import scholarchain.hadoop.sources.{SourceContext, SourceNormalizers}

/** J02 SourceNormalizeJob: OpenAlex, Crossref and ORCID envelope samples -> core SourceWork,
  * SourcePerson and Institution (+ rejects).
  *
  *   - input: one or more [[JsonEnvelopeInputFormat]] files per source, one mapper class per source
  *     (`MultipleInputs`): OpenAlex `results[]`, Crossref `message.items[]`, ORCID minimised
  *     `records[]`;
  *   - map out: key `sourceRecordId NUL sha256(line) NUL path NUL index(8)`, value an envelope with
  *     the record line and its kind; rejects are written map-side with locator `<array>[i]`;
  *   - partition and group: the source record ID (works, persons and institutions have distinct
  *     namespaces or ID prefixes, so they never share a group);
  *   - reduce: one distinct line per ID -> the record; identical copies -> one record (DUPLICATE,
  *     not counted for institutions, which many works share); differing copies -> every copy
  *     rejected (DUPLICATE_SOURCE_RECORD) and CONFLICT.
  */
object SourceNormalizeJob:
  final case class SourceFile(source: SourceType, path: Path)

  def configure(job: Job, inputs: Vector[SourceFile], output: Path, reducers: Int): Unit =
    val format = classOf[JsonEnvelopeInputFormat]
    inputs.foreach { f =>
      f.source match
        case SourceType.OPENALEX =>
          MultipleInputs.addInputPath(job, f.path, format, classOf[OpenAlexMapper])
        case SourceType.CROSSREF =>
          MultipleInputs.addInputPath(job, f.path, format, classOf[CrossrefMapper])
        case SourceType.ORCID =>
          MultipleInputs.addInputPath(job, f.path, format, classOf[OrcidMapper])
        case other => throw IllegalArgumentException(s"no source normalizer for $other")
    }
    job.setReducerClass(classOf[SourceRecordReducer])
    JobSupport.configureShuffleAndOutputs(job, PipelineJob.SourceNormalize, output, reducers)

  val WorkKind = "work"
  val PersonKind = "person"
  val InstitutionKind = "institution"

abstract class SourceEnvelopeMapper(source: SourceType, arrayPath: Vector[String])
    extends Mapper[Text, BytesWritable, Text, Text]:
  private var tc: TaskConf = uninitialized
  private var out: TaskOutputs = uninitialized
  private var ctx: SourceContext = uninitialized

  override def setup(context: Mapper[Text, BytesWritable, Text, Text]#Context): Unit =
    tc = TaskConf.read(context.getConfiguration)
    val snapshot = tc.sourceSnapshots.getOrElse(
      source.namespace,
      throw IllegalStateException(s"no snapshot label configured for ${source.namespace}")
    )
    ctx = SourceContext(
      source,
      snapshot,
      PipelineJob.SourceNormalize.step,
      tc.stepVersion,
      tc.runId,
      YearPolicy(tc.minYear, tc.snapshotYear + 1),
      tc.largeTeamThreshold
    )
    out = TaskOutputs(
      PipelineJob.SourceNormalize,
      tc.copy(snapshot = snapshot),
      new MultipleOutputs[Text, Text](context),
      TaskCounters(PipelineJob.SourceNormalize, context),
      source
    )
    out.counters.inc(CounterName.MAP_TASKS)

  /** Normalizes one item: `(kind, sourceRecordId, line)` records, or REJECT findings and the native
    * ID when one could be read.
    */
  protected def normalize(
      item: ujson.Value,
      ctx: SourceContext,
      out: TaskOutputs
  ): Either[(Vector[ValidationFinding], Option[String]), Vector[(String, String, String)]]

  override def map(
      key: Text,
      value: BytesWritable,
      context: Mapper[Text, BytesWritable, Text, Text]#Context
  ): Unit =
    val path = tc.relative(new Path(key.toString))
    val bytes = value.copyBytes()
    val fileLoc = RawLocation(
      path,
      0L,
      None,
      Hashing.sha256Hex(bytes),
      bytes.length.toLong,
      Excerpt.of(bytes, UTF_8, tc.limits.excerptChars)
    )
    val doc =
      DblpXml.decode(bytes, UTF_8).flatMap(t => Try(ujson.read(t)).toEither.left.map(_.toString))
    val items = doc.flatMap(d =>
      Try(arrayPath.foldLeft(d)((x, k) => x(k)).arr.toVector).toEither.left.map(_.toString)
    )
    items match
      case Left(err) =>
        out.counters.inc(CounterName.SCHEMA_FAILURE)
        out.reject(
          fileLoc.copy(locator = Some(arrayPath.mkString("."))),
          None,
          FindingCode.UNPARSEABLE_RECORD,
          "$",
          s"no ${arrayPath.mkString(".")} array: ${err.take(200)}"
        )
      case Right(xs) =>
        xs.zipWithIndex.foreach { (item, i) =>
          out.counters.inc(CounterName.INPUT)
          val text = ujson.write(item)
          val locator = s"${arrayPath.mkString(".")}[$i]"
          val loc = RawLocation.ofText(path, 0L, Some(locator), text, tc.limits.excerptChars)
          normalize(item, ctx, out) match
            case Left((findings, nativeId)) => out.reject(loc, nativeId, findings)
            case Right(records)             =>
              records.foreach { (kind, srid, line) =>
                // path and item index after the line digest: equal copies (one file or several)
                // reach the reducer in an order fixed by file name and position, never by the
                // order in which map outputs arrive
                val k = GroupedKey(
                  srid,
                  Hashing.sha256Hex(line.getBytes(UTF_8)),
                  path,
                  GroupedKey.padded(i.toLong, 8)
                )
                context.write(new Text(k), new Text(JobSupport.envelope(loc, line, "k" -> kind)))
              }
        }

  override def cleanup(context: Mapper[Text, BytesWritable, Text, Text]#Context): Unit =
    out.close()

class OpenAlexMapper extends SourceEnvelopeMapper(SourceType.OPENALEX, Vector("results")):
  override protected def normalize(
      item: ujson.Value,
      ctx: SourceContext,
      out: TaskOutputs
  ): Either[(Vector[ValidationFinding], Option[String]), Vector[(String, String, String)]] =
    SourceNormalizers.openAlexWork(item, ctx) match
      case Left(f)             => Left((f, SourceNormalizers.str(item, "id")))
      case Right((work, inst)) =>
        out.annotated(work.findings)
        val institutions =
          inst.map(i => (SourceNormalizeJob.InstitutionKind, i.institutionId.value, out.encode(i)))
        Right(
          (SourceNormalizeJob.WorkKind, work.sourceRecordId.value, out.encode(work)) +: institutions
        )

class CrossrefMapper extends SourceEnvelopeMapper(SourceType.CROSSREF, Vector("message", "items")):
  override protected def normalize(
      item: ujson.Value,
      ctx: SourceContext,
      out: TaskOutputs
  ): Either[(Vector[ValidationFinding], Option[String]), Vector[(String, String, String)]] =
    SourceNormalizers.crossrefWork(item, ctx) match
      case Left(f)     => Left((f, SourceNormalizers.str(item, "DOI")))
      case Right(work) =>
        out.annotated(work.findings)
        Right(Vector((SourceNormalizeJob.WorkKind, work.sourceRecordId.value, out.encode(work))))

class OrcidMapper extends SourceEnvelopeMapper(SourceType.ORCID, Vector("records")):
  override protected def normalize(
      item: ujson.Value,
      ctx: SourceContext,
      out: TaskOutputs
  ): Either[(Vector[ValidationFinding], Option[String]), Vector[(String, String, String)]] =
    SourceNormalizers.orcidPerson(item, ctx) match
      case Left(f)       => Left((f, SourceNormalizers.str(item, "orcid")))
      case Right(person) =>
        out.annotated(person.findings)
        Right(
          Vector((SourceNormalizeJob.PersonKind, person.sourceRecordId.value, out.encode(person)))
        )

class SourceRecordReducer extends Reducer[Text, Text, NullWritable, Text]:
  private var tc: TaskConf = uninitialized
  private var out: TaskOutputs = uninitialized

  override def setup(context: Reducer[Text, Text, NullWritable, Text]#Context): Unit =
    tc = TaskConf.read(context.getConfiguration)
    out = TaskOutputs(
      PipelineJob.SourceNormalize,
      tc,
      new MultipleOutputs[NullWritable, Text](context),
      TaskCounters(PipelineJob.SourceNormalize, context),
      SourceType.SCHOLARCHAIN
    )
    out.counters.inc(CounterName.REDUCE_TASKS)

  override def reduce(
      key: Text,
      values: java.lang.Iterable[Text],
      context: Reducer[Text, Text, NullWritable, Text]#Context
  ): Unit =
    val srid = GroupedKey.group(key.toString)
    val it = values.iterator()
    val (items, overflow) = JobSupport.bufferGroup(it, tc.limits.maxDuplicateGroup)
    val kind = items.headOption.flatMap(_.fields.get("k")).getOrElse("")
    val distinct = items.map(e => Hashing.sha256Hex(e.payload.getBytes(UTF_8))).distinct.size
    if overflow || distinct > 1 then
      out.counters.inc(CounterName.CONFLICT)
      val detail = s"differing $kind records share source record ID '$srid'"
      val native = Some(JobSupport.nativeId(srid))
      def rejectOne(e: JobSupport.Envelope): Unit =
        out.reject(e.loc, native, FindingCode.DUPLICATE_SOURCE_RECORD, "sourceRecordId", detail)
      items.foreach(rejectOne)
      while it.hasNext do rejectOne(JobSupport.readEnvelope(it.next().toString))
    else
      items.headOption.foreach { first =>
        kind match
          case SourceNormalizeJob.WorkKind =>
            out.write(Dataset.SourceWork, first.payload)
            out.counters.inc(CounterName.SOURCE_WORKS)
            out.counters.inc(CounterName.DUPLICATE, (items.size - 1).toLong)
          case SourceNormalizeJob.PersonKind =>
            out.write(Dataset.SourcePerson, first.payload)
            out.counters.inc(CounterName.SOURCE_PERSONS)
            out.counters.inc(CounterName.DUPLICATE, (items.size - 1).toLong)
          case _ =>
            out.write(Dataset.Institution, first.payload)
            out.counters.inc(CounterName.INSTITUTIONS)
        out.counters.inc(CounterName.ACCEPTED)
      }

  override def cleanup(context: Reducer[Text, Text, NullWritable, Text]#Context): Unit =
    out.close()
