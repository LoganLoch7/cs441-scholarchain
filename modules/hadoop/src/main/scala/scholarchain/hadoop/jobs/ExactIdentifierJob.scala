package scholarchain.hadoop.jobs

import org.apache.hadoop.fs.Path
import org.apache.hadoop.io.{LongWritable, NullWritable, Text}
import org.apache.hadoop.mapreduce.{Job, Mapper, Reducer}
import org.apache.hadoop.mapreduce.lib.input.{FileInputFormat, TextInputFormat}

import scholarchain.core.enums.IdentifierScheme
import scholarchain.core.id.StableRef
import scholarchain.core.model.{ExactIdentifierGroup, ExternalIdentifier, SourcePerson}
import scholarchain.core.model.{SourceWork, WorkRecord}
import scholarchain.hadoop.format.ExactGroupStats
import scholarchain.hadoop.io.GroupedKey
import scholarchain.hadoop.pipeline.{BlockingCounters, CounterName, Dataset, PipelineJob}

/** J03 ExactIdentifierJob: curated works, source works and persons -> core ExactIdentifierGroup
  * (evidence for entity resolution, never a match decision).
  *
  *   - input: TextInputFormat over `work`, `source-work`, `source-person` (decoded by
  *     schemaVersion);
  *   - map out: one occurrence per normalized identifier of a v1 group scheme, key `scheme TAB
  *     value NUL memberRef`, value the member ref. Work level: DOI, ARXIV, OPENALEX work IDs of
  *     work records; author level: ORCID and OPENALEX author IDs of DBLP mentions and source author
  *     positions, and the ORCID of a person record (`orcid-record:`). An identifier that has no
  *     normalized value (for example the ORCID sample's `11589/246923`) has no key: MISSING_KEY;
  *   - partition and group: `scheme TAB value` only, so a reducer sees one identifier's members in
  *     code-point order;
  *   - reduce: the members stream (canonical byte order) into the core
  *     `ExactIdentifierGroup.Aggregator` with the configured member limit, in bounded memory (at
  *     most maxIdentifierGroupMembers retained refs plus the open author-record prefixes); any
  *     finding fails the task. A truncated group is counted IDENTIFIER_GROUP_LARGE; each reducer
  *     writes `hadoop-exact-group-stats-v1` (peak retained refs, peak open records). Complete
  *     membership of a truncated group is recoverable from the blocking job's IDENTIFIER_GROUP
  *     CandidateBlock ONLY for schemes that have a blocking-v1 identifier key (DOI, ARXIV, OpenAlex
  *     work IDs, ORCID); it is NOT recoverable for OpenAlex author (`A`) groups, which have no
  *     `id-*` blocking kind. Status counters GROUP_STATUS.<status>.
  */
object ExactIdentifierJob:
  val Separator = "\t"

  def configure(job: Job, inputs: Vector[Path], output: Path, reducers: Int): Unit =
    job.setInputFormatClass(classOf[TextInputFormat])
    inputs.foreach(p => FileInputFormat.addInputPath(job, p))
    job.setMapperClass(classOf[ExactIdentifierMapper])
    job.setReducerClass(classOf[ExactIdentifierReducer])
    JobSupport.configureShuffleAndOutputs(job, PipelineJob.ExactIdentifier, output, reducers)

  /** Occurrences `(scheme, normalized value, member ref)` and the number of identifiers that had no
    * normalized value (missing keys).
    */
  final case class Occurrences(found: Vector[(IdentifierScheme, String, StableRef)], missing: Int)

  private def ref(s: String): Option[StableRef] = StableRef.parse(s).toOption

  private def ids(
      xs: Vector[ExternalIdentifier],
      schemes: Set[IdentifierScheme],
      member: Option[StableRef],
      openAlexPrefix: String
  ): Occurrences =
    val relevant = xs.filter(e => schemes.contains(e.scheme))
    val found = for
      e <- relevant
      v <- e.normalized.toVector
      if e.scheme != IdentifierScheme.OPENALEX || v.startsWith(openAlexPrefix)
      m <- member.toVector
    yield (e.scheme, v, m)
    Occurrences(found, relevant.count(_.normalized.isEmpty))

  private def merge(os: Vector[Occurrences]): Occurrences =
    Occurrences(os.flatMap(_.found), os.map(_.missing).sum)

  def ofWork(w: WorkRecord): Occurrences =
    val wr = ref(w.workId.value)
    val work = Occurrences(
      (w.doi.flatMap(_.value).map((IdentifierScheme.DOI, _)).toVector ++
        w.arxivId.flatMap(_.value).map((IdentifierScheme.ARXIV, _)).toVector)
        .flatMap((s, v) => wr.map((s, v, _)).toVector),
      w.doi.count(_.value.isEmpty) + w.arxivId.count(_.value.isEmpty)
    )
    val extra = ids(
      w.externalIds,
      Set(IdentifierScheme.DOI, IdentifierScheme.ARXIV, IdentifierScheme.OPENALEX),
      wr,
      "W"
    )
    val mentions = w.authors.map(m =>
      ids(m.sourceAuthorIds, Set(IdentifierScheme.ORCID), ref(m.mentionId.value), "A")
    )
    merge(Vector(work, extra) ++ mentions)

  def ofSourceWork(w: SourceWork): Occurrences =
    val wr = ref(w.sourceRecordId.value)
    val doi = Occurrences(
      w.doi.flatMap(_.value).toVector.flatMap(v => wr.map((IdentifierScheme.DOI, v, _)).toVector),
      w.doi.count(_.value.isEmpty)
    )
    val extra = ids(
      w.externalIds,
      Set(IdentifierScheme.DOI, IdentifierScheme.ARXIV, IdentifierScheme.OPENALEX),
      wr,
      "W"
    )
    val authors = w.authors.map(a =>
      ids(
        a.sourceAuthorIds,
        Set(IdentifierScheme.ORCID, IdentifierScheme.OPENALEX),
        w.authorRef(a.position).toOption,
        "A"
      )
    )
    merge(Vector(doi, extra) ++ authors)

  /** A person contributes its own ORCID; its work DOIs are not group members (a person is not a
    * work record) but every DOI without a normalized value is a missing key.
    */
  def ofPerson(p: SourcePerson): Occurrences =
    val own = (p.orcid.value, p.ref) match
      case (Some(o), Some(r)) => Vector((IdentifierScheme.ORCID, o, r))
      case _                  => Vector.empty
    Occurrences(own, p.workDois.count(_.value.isEmpty))

  def groupKey(scheme: IdentifierScheme, value: String): String = s"$scheme$Separator$value"

class ExactIdentifierMapper extends CuratedLineMapper(PipelineJob.ExactIdentifier):
  override protected def mapRecord(
      record: CuratedRecord,
      loc: RawLocation,
      line: String,
      context: Mapper[LongWritable, Text, Text, Text]#Context
  ): Unit =
    val occ = record match
      case CuratedRecord.Work(w)   => ExactIdentifierJob.ofWork(w)
      case CuratedRecord.Source(w) => ExactIdentifierJob.ofSourceWork(w)
      case CuratedRecord.Person(p) => ExactIdentifierJob.ofPerson(p)
      case _                       => ExactIdentifierJob.Occurrences(Vector.empty, 0)
    out.counters.inc(CounterName.MISSING_KEY, occ.missing.toLong)
    occ.found.foreach { (scheme, value, member) =>
      if !GroupedKey.hasNul(value) then
        out.counters.inc(CounterName.IDENTIFIER_OCCURRENCES)
        val k = GroupedKey(ExactIdentifierJob.groupKey(scheme, value), member.value)
        context.write(new Text(k), new Text(member.value))
    }

class ExactIdentifierReducer extends DerivedReducer(PipelineJob.ExactIdentifier):
  private var groups = 0L
  private var peakRetained = 0L
  private var peakOpen = 0L
  private var largest = 0L

  /** One `hadoop-exact-group-stats-v1` line per reducer (max-merged into the run report). */
  override protected def finishing(): Unit =
    out.writeRecord(
      Dataset.ExactGroupStatsData,
      ExactGroupStats(groups, peakRetained, peakOpen, largest)
    )

  override def reduce(
      key: Text,
      values: java.lang.Iterable[Text],
      context: Reducer[Text, Text, NullWritable, Text]#Context
  ): Unit =
    val group = GroupedKey.group(key.toString)
    val i = group.indexOf(ExactIdentifierJob.Separator)
    val scheme = IdentifierScheme.valueOf(group.substring(0, i))
    val value = group.substring(i + 1)
    // Members arrive in canonical order: the key is `group NUL ref` and the sort is Text's raw
    // byte order (UTF-8 = code-point order), so within one group the refs are sorted by their
    // bytes. They are streamed into the core Aggregator, which skips consecutive repeats and
    // retains at most maxIdentifierGroupMembers refs; no member collection is built here.
    val agg = ExactIdentifierGroup.Aggregator(
      scheme,
      value,
      tc.limits.maxIdentifierGroupMembers,
      JobSupport.derivedProvenance(PipelineJob.ExactIdentifier, tc)
    )
    val it = values.iterator()
    while it.hasNext do
      val m = it.next().toString
      // the mapper wrote only parsed refs: an unparseable one is a defect, never dropped
      val ref = StableRef
        .parse(m)
        .fold(e => throw IllegalStateException(s"identifier group $key: member $m: $e"), identity)
      val findings = agg.add(ref)
      if findings.nonEmpty then
        throw IllegalStateException(
          s"identifier group $group: member $m: ${findings.mkString("; ")}"
        )
      peakRetained = math.max(peakRetained, agg.retainedSize.toLong)
    peakOpen = math.max(peakOpen, agg.peakOpenRecords.toLong)
    agg.result() match
      case Left(f) =>
        throw IllegalStateException(s"identifier group $group is invalid: ${f.mkString("; ")}")
      case Right(g) =>
        out.writeRecord(Dataset.ExactGroup, g)
        groups += 1
        largest = math.max(largest, g.memberCount)
        out.counters.inc(CounterName.IDENTIFIER_GROUP_MEMBERS, g.memberCount)
        out.counters.inc(CounterName.IDENTIFIER_GROUPS)
        out.counters.incName(BlockingCounters.groupStatus(g.status.toString))
        if g.truncated then out.counters.inc(CounterName.IDENTIFIER_GROUP_LARGE)
        if g.status == scholarchain.core.model.ExactGroupStatus.DUPLICATE then
          out.counters.inc(CounterName.DUPLICATE)
        if g.status == scholarchain.core.model.ExactGroupStatus.CONFLICT then
          out.counters.inc(CounterName.CONFLICT)
