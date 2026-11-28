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
import scholarchain.core.json.Wire
import scholarchain.core.model.WorkRecord
import scholarchain.core.validation.{FindingCode, ValidationFinding}
import scholarchain.hadoop.dblp.{DblpSparql, DblpXml}
import scholarchain.hadoop.format.{Excerpt, HadoopSkip}
import scholarchain.hadoop.io.{GroupedKey, JsonEnvelopeInputFormat}
import scholarchain.hadoop.pipeline.{CounterName, Dataset, PipelineJob, TaskConf, TaskCounters}

/** J01s DblpSparqlExtractJob: the committed dblp SPARQL results JSON (works + authorships) -> core
  * WorkRecord, AuthorMention and DblpWorkMetadata, by a reduce-side join on the dblp key.
  *
  *   - input: one or more works files and one or more authorships files, each a
  *     [[JsonEnvelopeInputFormat]] file (whole file, never split, one map task per file);
  *   - map out: works `key NUL 0 NUL path NUL index(8)`, authorships `key NUL 1 NUL ordinal(8) NUL
  *     path NUL index(8)` (path = input-root-relative file path); value an envelope with the
  *     binding and its location (`results.bindings[i]`). The path part makes the order of equal
  *     work bindings, and of rows sharing an ordinal, a function of the file names only (never of
  *     the order in which map outputs arrive), so the output does not depend on the file order;
  *   - partition and group: the dblp key only, so a reducer sees the work bindings first and then
  *     its authorships in ordinal order, across all files;
  *   - reduce: join; identical work bindings (any files) are one work (DUPLICATE), differing ones
  *     are rejected (CONFLICT); ordinals must be exactly 1..n and n must equal `numberOfCreators`.
  */
object DblpSparqlExtractJob:
  def configure(
      job: Job,
      works: Vector[Path],
      authorships: Vector[Path],
      output: Path,
      reducers: Int
  ): Unit =
    require(works.nonEmpty && authorships.nonEmpty, "works and authorships need a file each")
    works.foreach(p =>
      MultipleInputs.addInputPath(
        job,
        p,
        classOf[JsonEnvelopeInputFormat],
        classOf[SparqlWorksMapper]
      )
    )
    authorships.foreach(p =>
      MultipleInputs.addInputPath(
        job,
        p,
        classOf[JsonEnvelopeInputFormat],
        classOf[SparqlAuthorshipsMapper]
      )
    )
    job.setReducerClass(classOf[SparqlJoinReducer])
    JobSupport.configureShuffleAndOutputs(job, PipelineJob.DblpSparqlExtract, output, reducers)

  val WorkTag = "W"
  val AuthorshipTag = "A"

abstract class SparqlEnvelopeMapper(isWork: Boolean)
    extends Mapper[Text, BytesWritable, Text, Text]:
  private var tc: TaskConf = uninitialized
  private var out: TaskOutputs = uninitialized

  private def expectedVars: Vector[String] =
    if isWork then DblpSparql.WorkVars else DblpSparql.AuthorshipVars

  override def setup(context: Mapper[Text, BytesWritable, Text, Text]#Context): Unit =
    tc = TaskConf.read(context.getConfiguration)
    out = TaskOutputs(
      PipelineJob.DblpSparqlExtract,
      tc,
      new MultipleOutputs[Text, Text](context),
      TaskCounters(PipelineJob.DblpSparqlExtract, context),
      SourceType.DBLP
    )
    out.counters.inc(CounterName.MAP_TASKS)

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
    def schemaFailure(locator: String, detail: String): Unit =
      out.counters.inc(CounterName.SCHEMA_FAILURE)
      out.reject(
        fileLoc.copy(locator = Some(locator)),
        None,
        FindingCode.UNPARSEABLE_RECORD,
        locator,
        detail
      )
    val doc =
      DblpXml.decode(bytes, UTF_8).flatMap(t => Try(ujson.read(t)).toEither.left.map(_.toString))
    doc match
      case Left(err) => schemaFailure("$", s"not a JSON document: ${err.take(200)}")
      case Right(d)  =>
        if !DblpSparql.vars(d).contains(expectedVars) then
          schemaFailure("head.vars", s"expected head.vars ${expectedVars.mkString(",")}")
        else
          DblpSparql.bindings(d) match
            case None     => schemaFailure("results.bindings", "no results.bindings array")
            case Some(bs) => bs.zipWithIndex.foreach((b, i) => binding(path, b, i, context))

  private def binding(
      path: String,
      b: ujson.Value,
      i: Int,
      context: Mapper[Text, BytesWritable, Text, Text]#Context
  ): Unit =
    out.counters.inc(CounterName.INPUT)
    val text = ujson.write(b)
    val loc =
      RawLocation.ofText(path, 0L, Some(s"results.bindings[$i]"), text, tc.limits.excerptChars)
    val publ = DblpSparql.value(b, "publ")
    DblpSparql.keyOf(b) match
      case None =>
        out.reject(
          loc,
          publ,
          FindingCode.MISSING_SOURCE_ID,
          "publ",
          "no https://dblp.org/rec/<key> IRI"
        )
      case Some(k) if GroupedKey.hasNul(k) =>
        out.reject(loc, publ, FindingCode.MALFORMED_STABLE_ID, "publ", "key contains NUL")
      case Some(k) =>
        if isWork then
          val shuffleKey = GroupedKey(k, "0", path, GroupedKey.padded(i.toLong, 8))
          context.write(
            new Text(shuffleKey),
            new Text(JobSupport.envelope(loc, text, "t" -> DblpSparqlExtractJob.WorkTag))
          )
        else
          DblpSparql.ordinalOf(b) match
            case None =>
              out.reject(
                loc,
                Some(k),
                FindingCode.AUTHOR_SEQUENCE_CORRUPT,
                "ordinal",
                "missing or invalid ordinal"
              )
            case Some(o) =>
              val shuffleKey = GroupedKey(
                k,
                "1",
                GroupedKey.padded(o.toLong, 8),
                path,
                GroupedKey.padded(i.toLong, 8)
              )
              context.write(
                new Text(shuffleKey),
                new Text(
                  JobSupport.envelope(
                    loc,
                    text,
                    "t" -> DblpSparqlExtractJob.AuthorshipTag,
                    "ordinal" -> o.toString
                  )
                )
              )

  override def cleanup(context: Mapper[Text, BytesWritable, Text, Text]#Context): Unit =
    out.close()

class SparqlWorksMapper extends SparqlEnvelopeMapper(true)
class SparqlAuthorshipsMapper extends SparqlEnvelopeMapper(false)

class SparqlJoinReducer extends Reducer[Text, Text, NullWritable, Text]:
  private var tc: TaskConf = uninitialized
  private var out: TaskOutputs = uninitialized

  override def setup(context: Reducer[Text, Text, NullWritable, Text]#Context): Unit =
    tc = TaskConf.read(context.getConfiguration)
    out = TaskOutputs(
      PipelineJob.DblpSparqlExtract,
      tc,
      new MultipleOutputs[NullWritable, Text](context),
      TaskCounters(PipelineJob.DblpSparqlExtract, context),
      SourceType.DBLP
    )
    out.counters.inc(CounterName.REDUCE_TASKS)

  private def rejectAll(
      envs: Vector[JobSupport.Envelope],
      key: String,
      findings: Vector[ValidationFinding]
  ): Unit =
    envs.foreach(e => out.reject(e.loc, Some(key), findings))

  private def one(code: FindingCode, field: String, detail: String) =
    Vector(ValidationFinding.of(code, field, detail))

  override def reduce(
      key: Text,
      values: java.lang.Iterable[Text],
      context: Reducer[Text, Text, NullWritable, Text]#Context
  ): Unit =
    val dblpKey = GroupedKey.group(key.toString)
    val max = tc.limits.maxSparqlGroupRows
    val it = values.iterator()
    val (items, overflow) = JobSupport.bufferGroup(it, max)
    if overflow then
      val f =
        one(FindingCode.RECORD_TOO_LARGE, "publ", s"more than $max rows share key '$dblpKey'")
      out.counters.inc(CounterName.RECORD_TOO_LARGE)
      rejectAll(items, dblpKey, f)
      while it.hasNext do
        out.reject(JobSupport.readEnvelope(it.next().toString).loc, Some(dblpKey), f)
    else join(dblpKey, items)

  private def join(dblpKey: String, items: Vector[JobSupport.Envelope]): Unit =
    val works = items.filter(_.fields.get("t").contains(DblpSparqlExtractJob.WorkTag))
    val auths = items.filter(_.fields.get("t").contains(DblpSparqlExtractJob.AuthorshipTag))
    if works.isEmpty then
      out.counters.inc(CounterName.ORPHAN_AUTHORSHIP, auths.size.toLong)
      rejectAll(
        auths,
        dblpKey,
        one(FindingCode.INVARIANT_VIOLATED, "publ", "authorship row without a work binding")
      )
    else if works.map(_.loc.rawSha256).distinct.size > 1 then
      out.counters.inc(CounterName.CONFLICT)
      rejectAll(
        works ++ auths,
        dblpKey,
        one(
          FindingCode.DUPLICATE_SOURCE_RECORD,
          "publ",
          s"differing work bindings share key '$dblpKey'"
        )
      )
    else
      out.counters.inc(CounterName.DUPLICATE, (works.size - 1).toLong)
      val w = works.head
      // ordinal groups, already in ordinal order (secondary sort)
      val byOrdinal = auths.foldLeft(Vector.empty[(Int, Vector[JobSupport.Envelope])]) { (acc, e) =>
        val o = e.fields.get("ordinal").flatMap(_.toIntOption).getOrElse(-1)
        acc.lastOption match
          case Some((last, es)) if last == o => acc.init :+ (last -> (es :+ e))
          case _                             => acc :+ (o -> Vector(e))
      }
      val conflictingRows = byOrdinal.exists(_._2.map(_.loc.rawSha256).distinct.size > 1)
      val ordinals = byOrdinal.map(_._1)
      val wBinding = ujson.read(w.payload)
      val declared = DblpSparql.numberOfCreators(wBinding)
      val problem =
        if conflictingRows then Some("differing authorship rows share one ordinal")
        else if ordinals != (1 to ordinals.size).toVector then
          Some(s"ordinals ${ordinals.mkString(",")} are not exactly 1..${ordinals.size}")
        else if declared.exists(_ != ordinals.size) then
          Some(s"numberOfCreators ${declared.getOrElse(0)} != ${ordinals.size} authorship rows")
        else None
      problem match
        case Some(p) =>
          rejectAll(
            works.take(1) ++ auths,
            dblpKey,
            one(FindingCode.AUTHOR_SEQUENCE_CORRUPT, "ordinal", p)
          )
        case None =>
          out.counters.inc(CounterName.DUPLICATE, byOrdinal.map(_._2.size - 1).sum.toLong)
          val chosen = byOrdinal.map(g => ujson.read(g._2.head.payload))
          DblpSparql.toRaw(wBinding, chosen) match
            case Left(err) =>
              rejectAll(
                works.take(1) ++ auths,
                dblpKey,
                one(FindingCode.UNPARSEABLE_RECORD, "$", err)
              )
            case Right(raw) =>
              if !tc.recordTypes.contains(raw.recordType) then
                out.counters.inc(CounterName.SKIPPED_TYPE)
                out.writeRecord(
                  Dataset.Skipped,
                  HadoopSkip(
                    PipelineJob.DblpSparqlExtract.step,
                    tc.snapshot,
                    w.loc.inputPath,
                    w.loc.byteOffset,
                    raw.recordType,
                    raw.key,
                    w.loc.rawSha256,
                    tc.runId
                  )
                )
              else
                val ctxN = DblpXmlExtractJob.normalizeContext(PipelineJob.DblpSparqlExtract, tc)
                DblpXmlExtractJob.normalize(raw, ctxN, out) match
                  case Left(findings) => rejectAll(works.take(1) ++ auths, dblpKey, findings)
                  case Right((workLine, metaLine)) =>
                    val work = Wire
                      .decode[WorkRecord](workLine)
                      .fold(f => throw IllegalStateException(f.mkString), identity)
                    out.write(Dataset.Work, workLine)
                    out.write(Dataset.DblpMetadata, metaLine)
                    work.authors.foreach(m => out.writeRecord(Dataset.AuthorMention, m))
                    out.annotated(work.findings)
                    out.counters.inc(CounterName.ACCEPTED)
                    out.counters.inc(CounterName.METADATA)
                    out.counters.inc(CounterName.MENTIONS, work.authors.size.toLong)

  override def cleanup(context: Reducer[Text, Text, NullWritable, Text]#Context): Unit =
    out.close()
