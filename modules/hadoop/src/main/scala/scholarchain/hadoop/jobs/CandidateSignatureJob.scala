package scholarchain.hadoop.jobs

import org.apache.hadoop.fs.Path
import org.apache.hadoop.io.{LongWritable, NullWritable, Text}
import org.apache.hadoop.mapreduce.{Job, Mapper, Reducer}
import org.apache.hadoop.mapreduce.lib.input.{FileInputFormat, TextInputFormat}

import scholarchain.core.blocking.{BlockingExclusion, CandidateEntityKind, CandidateSignature}
import scholarchain.core.blocking.{DegenerateReason, ResearcherSignature, WorkSignature}
import scholarchain.core.model.{DblpWorkMetadata, SourceWork, WorkRecord}
import scholarchain.core.validation.FindingCode
import scholarchain.hadoop.blocking.BlockMechanics
import scholarchain.hadoop.io.GroupedKey
import scholarchain.hadoop.pipeline.{BlockingCounters, CounterName, Dataset, PipelineJob}
import scholarchain.hadoop.pipeline.TaskConf

/** J04 CandidateSignatureJob: curated records -> core CandidateSignature (one per ref) and
  * BlockingExclusion (degenerate names or titles), built ONLY with the core signature builders.
  *
  *   - input: TextInputFormat over `work`, `dblp-work-metadata`, `source-work`, `source-person`;
  *   - map out: key `recordId NUL tag` (tag 0 = record, 1 = DBLP metadata), value the line, so a
  *     DBLP work meets its metadata sidecar in one group (record-to-signature join);
  *   - partition and group: the record ID;
  *   - reduce: DBLP work -> `ResearcherSignature.forDblpMention` per position and
  *     `WorkSignature.forDblpWork(work, metadata)`; source work -> `forSourceAuthor` per position
  *     and `forSourceWork`; person -> `forPerson`. A signature whose core keys are degenerate gets
  *     a BlockingExclusion (DEGENERATE_NAME.<reason> / DEGENERATE_TITLE.<reason>) and keeps its
  *     identifier keys. A group with differing record lines is rejected (DUPLICATE_SOURCE_RECORD).
  */
object CandidateSignatureJob:
  def configure(job: Job, inputs: Vector[Path], output: Path, reducers: Int): Unit =
    job.setInputFormatClass(classOf[TextInputFormat])
    inputs.foreach(p => FileInputFormat.addInputPath(job, p))
    job.setMapperClass(classOf[CandidateSignatureMapper])
    job.setReducerClass(classOf[CandidateSignatureReducer])
    JobSupport.configureShuffleAndOutputs(job, PipelineJob.CandidateSignature, output, reducers)

  def researcher(s: ResearcherSignature, tc: TaskConf): CandidateSignature =
    CandidateSignature(
      ref = s.ref,
      entityKind = CandidateEntityKind.RESEARCHER,
      researcher = Some(s),
      signatureDigest = CandidateSignature.digestOf(s),
      blockingVersion = tc.blockingVersion,
      runId = tc.runId,
      provenance = JobSupport.derivedProvenance(PipelineJob.CandidateSignature, tc)
    )

  def work(s: WorkSignature, tc: TaskConf): CandidateSignature =
    CandidateSignature(
      ref = s.ref,
      entityKind = CandidateEntityKind.WORK,
      work = Some(s),
      signatureDigest = CandidateSignature.digestOf(s),
      blockingVersion = tc.blockingVersion,
      runId = tc.runId,
      provenance = JobSupport.derivedProvenance(PipelineJob.CandidateSignature, tc)
    )

  /** All signatures of one record group (DBLP work with optional metadata, source work, person). */
  def signatures(records: Vector[CuratedRecord], tc: TaskConf): Vector[CandidateSignature] =
    val meta = records.collectFirst { case CuratedRecord.Metadata(m) => m }
    records.flatMap {
      case CuratedRecord.Work(w)   => ofDblp(w, meta, tc)
      case CuratedRecord.Source(w) => ofSource(w, tc)
      case CuratedRecord.Person(p) =>
        ResearcherSignature.forPerson(p).map(researcher(_, tc)).toVector
      case _ => Vector.empty
    }

  private def ofDblp(
      w: WorkRecord,
      meta: Option[DblpWorkMetadata],
      tc: TaskConf
  ): Vector[CandidateSignature] =
    w.authors
      .flatMap(m => ResearcherSignature.forDblpMention(w, m.position))
      .map(researcher(_, tc)) ++
      WorkSignature.forDblpWork(w, meta).map(work(_, tc)).toVector

  private def ofSource(w: SourceWork, tc: TaskConf): Vector[CandidateSignature] =
    w.authors
      .flatMap(a => ResearcherSignature.forSourceAuthor(w, a.position))
      .map(researcher(_, tc)) ++
      WorkSignature.forSourceWork(w).map(work(_, tc)).toVector

  def isName(r: DegenerateReason): Boolean =
    r == DegenerateReason.NAME_EMPTY || r == DegenerateReason.NAME_STOPLISTED ||
      r == DegenerateReason.FAMILY_TOO_SHORT

class CandidateSignatureMapper extends CuratedLineMapper(PipelineJob.CandidateSignature):
  override protected def mapRecord(
      record: CuratedRecord,
      loc: RawLocation,
      line: String,
      context: Mapper[LongWritable, Text, Text, Text]#Context
  ): Unit =
    val target = record match
      case CuratedRecord.Work(w)     => Some(w.workId.value -> "0")
      case CuratedRecord.Metadata(m) => Some(m.workId.value -> "1")
      case CuratedRecord.Source(w)   => Some(w.sourceRecordId.value -> "0")
      case CuratedRecord.Person(p)   => Some(p.sourceRecordId.value -> "0")
      case _                         => None
    target.foreach { (id, tag) =>
      val k = GroupedKey(id, tag, loc.rawSha256)
      context.write(new Text(k), new Text(JobSupport.envelope(loc, line)))
    }

class CandidateSignatureReducer extends DerivedReducer(PipelineJob.CandidateSignature):
  override def reduce(
      key: Text,
      values: java.lang.Iterable[Text],
      context: Reducer[Text, Text, NullWritable, Text]#Context
  ): Unit =
    val id = GroupedKey.group(key.toString)
    val it = values.iterator()
    val (items, overflow) = JobSupport.bufferGroup(it, tc.limits.maxDuplicateGroup)
    val decoded = items.map(e => e -> Curated.decode(e.payload))
    // a line that decoded in the mapper but not here is rejected visibly (SCHEMA_FAILURE)
    decoded.collect { case (e, Left(f)) => e -> f }.foreach { (e, f) =>
      out.counters.inc(CounterName.SCHEMA_FAILURE)
      out.reject(e.loc, Some(JobSupport.nativeId(id)), f)
    }
    val records = decoded.collect { case (_, Right(r)) => r }
    val isMeta: CuratedRecord => Boolean = {
      case CuratedRecord.Metadata(_) => true
      case _                         => false
    }
    val main = decoded.filter((_, r) => r.exists(x => !isMeta(x)))
    val meta = decoded.filter((_, r) => r.exists(isMeta))
    // differing record lines OR differing metadata sidecars for one ID: every copy is rejected
    if overflow || main.map(_._1.loc.rawSha256).distinct.size > 1 ||
      meta.map(_._1.loc.rawSha256).distinct.size > 1
    then
      out.counters.inc(CounterName.CONFLICT)
      val detail = s"differing records share record ID '$id'"
      def rejectOne(e: JobSupport.Envelope): Unit =
        val native = Some(JobSupport.nativeId(id))
        out.reject(e.loc, native, FindingCode.DUPLICATE_SOURCE_RECORD, "recordId", detail)
      // undecodable lines were already rejected above; each line gets exactly one reject
      decoded.collect { case (e, Right(_)) => e }.foreach(rejectOne)
      while it.hasNext do rejectOne(JobSupport.readEnvelope(it.next().toString))
    else
      val distinct = records.filterNot(isMeta).take(1) ++ records.filter(isMeta).take(1)
      CandidateSignatureJob.signatures(distinct, tc).foreach { sig =>
        out.writeRecord(Dataset.Signature, sig)
        out.counters.inc(CounterName.SIGNATURES)
        BlockMechanics.keysOf(sig).degenerate.foreach { reason =>
          out.writeRecord(
            Dataset.Exclusion,
            BlockingExclusion(
              sig.ref,
              reason,
              tc.blockingVersion,
              tc.runId,
              JobSupport.derivedProvenance(PipelineJob.CandidateSignature, tc)
            )
          )
          val name =
            if CandidateSignatureJob.isName(reason) then
              BlockingCounters.degenerateName(reason.toString)
            else BlockingCounters.degenerateTitle(reason.toString)
          out.counters.incName(name)
        }
      }
