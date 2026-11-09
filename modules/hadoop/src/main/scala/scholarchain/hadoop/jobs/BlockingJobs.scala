package scholarchain.hadoop.jobs

import scala.compiletime.uninitialized
import scala.util.Try

import org.apache.hadoop.fs.Path
import org.apache.hadoop.io.{LongWritable, NullWritable, Text}
import org.apache.hadoop.mapreduce.{Job, Mapper, Reducer}
import org.apache.hadoop.mapreduce.lib.input.{FileInputFormat, FileSplit, TextInputFormat}
import org.apache.hadoop.mapreduce.lib.output.MultipleOutputs

import scholarchain.core.blocking.{BlockId, BlockKey, BlockStatus, Blocking, CandidateBlock}
import scholarchain.core.blocking.{CandidateBlockMember, CandidateBlockMembers}
import scholarchain.core.blocking.{CandidateFeatures, CandidateSignature, MatchCandidate}
import scholarchain.core.blocking.{ResearcherSignature, WorkSignature}
import scholarchain.core.enums.SourceType
import scholarchain.core.id.{CodePointOrder, StableRef}
import scholarchain.core.json.ScholarJson
import scholarchain.core.provenance.Provenance
import scholarchain.core.validation.{FindingCode, Normalize}
import scholarchain.hadoop.blocking.{BlockMechanics, BlockStreamer}
import scholarchain.hadoop.format.{BlockStats, MemberWithoutCandidates}
import scholarchain.hadoop.io.GroupedKey
import scholarchain.hadoop.pipeline.{BlockingCounters, CounterName, Dataset, PipelineJob}
import scholarchain.hadoop.pipeline.{TaskConf, TaskCounters}

/** Hadoop-internal line formats between the blocking jobs (not shared contracts). They carry a
  * blocking MEMBER: the run-free part of a CandidateSignature, `{"entityKind", "researcher" |
  * "work", "signatureDigest"}` as structured JSON. Run-bearing fields (`runId`, `provenance`) are
  * never embedded, so the intermediates are byte-identical across executions; the consuming task
  * rebuilds the CandidateSignature with its own run (`signatureOf`).
  *
  *   - `hadoop-fallback-member-v1`: `{"kind", "level", "payload", "parent", "member"}`, one member
  *     re-keyed one level down from the oversize block `parent`;
  *   - `hadoop-pair-occurrence-v1`: `{"pairId", "blockKey", "a", "b"}`, one emitted pair of one
  *     EMITTED block with both members (canonical order).
  */
object BlockingLines:
  val FallbackVersion = "hadoop-fallback-member-v1"
  val OccurrenceVersion = "hadoop-pair-occurrence-v1"

  /** The run-free member JSON of a signature. */
  def memberOf(s: CandidateSignature): ujson.Value =
    val o = ujson.Obj("entityKind" -> ujson.Str(s.entityKind.toString))
    s.researcher.foreach(r => o("researcher") = ScholarJson.writeJs(r))
    s.work.foreach(w => o("work") = ScholarJson.writeJs(w))
    o("signatureDigest") = ujson.Str(s.signatureDigest)
    o

  /** Rebuilds the CandidateSignature of a member in the current task's run (core builders' digest;
    * a mismatch with the carried digest is a defect).
    */
  def signatureOf(member: ujson.Value, tc: TaskConf): CandidateSignature =
    val o = member.obj
    val sig = o.get("researcher") match
      case Some(r) => CandidateSignatureJob.researcher(ScholarJson.read[ResearcherSignature](r), tc)
      case None    => CandidateSignatureJob.work(ScholarJson.read[WorkSignature](o("work")), tc)
    if sig.signatureDigest != o("signatureDigest").str then
      throw IllegalStateException(s"member ${sig.ref.value}: signature digest mismatch")
    sig

  def keyMember(key: BlockKey, parent: Option[BlockId], member: ujson.Value): String =
    ujson.write(
      ujson.Obj(
        "schemaVersion" -> ujson.Str(FallbackVersion),
        "kind" -> ujson.Str(key.kind),
        "level" -> ujson.Num(key.level.toDouble),
        "payload" -> ujson.Str(key.payload),
        "parent" -> ujson.Str(parent.fold("")(_.value)),
        "member" -> member
      )
    )

  final case class KeyMember(key: BlockKey, parent: Option[String], member: ujson.Value)

  def readKeyMember(line: String): Either[String, KeyMember] =
    Try {
      val o = ujson.read(line)
      require(o("schemaVersion").str == FallbackVersion, "not a fallback member line")
      KeyMember(
        BlockKey(o("kind").str, o("level").num.toInt, o("payload").str),
        Option(o("parent").str).filter(_.nonEmpty),
        o("member")
      )
    }.toEither.left.map(_.toString)

  def occurrence(pairId: String, blockKey: String, a: ujson.Value, b: ujson.Value): String =
    ujson.write(
      ujson.Obj(
        "schemaVersion" -> ujson.Str(OccurrenceVersion),
        "pairId" -> ujson.Str(pairId),
        "blockKey" -> ujson.Str(blockKey),
        "a" -> a,
        "b" -> b
      )
    )

  final case class Occurrence(pairId: String, blockKey: String, a: ujson.Value, b: ujson.Value)

  def readOccurrence(line: String): Either[String, Occurrence] =
    Try {
      val o = ujson.read(line)
      require(o("schemaVersion").str == OccurrenceVersion, "not a pair occurrence line")
      Occurrence(o("pairId").str, o("blockKey").str, o("a"), o("b"))
    }.toEither.left.map(_.toString)

/** J05 BlockingKeyJob, one MapReduce pass per key level (blocking-v1, spec sections 1 to 3).
  *
  *   - level 1 input: `candidate-signature`; each signature's core keys (`Blocking.researcherKeys`
  *     / `workKeys`: K1, `rdp` and identifier keys); levels 2 and 3 input: the fallback members of
  *     the earlier passes whose key has this level (`rn -> rnc` arrives at level 3 directly);
  *   - map out: key `renderedKey NUL memberRef`, value a fallback-member line;
  *   - partition and group: the rendered key only; members arrive in code-point order;
  *   - reduce: block size = distinct members. Identifier keys -> IDENTIFIER_GROUP block (members in
  *     full, never pairs, never fallback). Singleton -> BLOCK_SINGLETON, no record. Size <=
  *     maxBlockSize -> EMITTED: pairs enumerated with core eligibility and identifier-group
  *     coverage, written as pair occurrences. Larger -> OVERSIZE_FALLBACK (members re-keyed one
  *     level down with core fallback rules, written as fallback members) or OVERSIZE_UNRESOLVED (no
  *     lower level: no pairs). Every block above singleton is written as a core CandidateBlock
  *     (exact memberCount and membersDigest, no member list) and its members as core
  *     CandidateBlockMember lines (candidate-block-member, ordinals 1..N in code-point ref order),
  *     streamed by [[scholarchain.hadoop.blocking.BlockStreamer]] in one pass; each member line is
  *     checked by the core Verifier before it is written, and the block line is written last;
  *   - each reducer writes `hadoop-block-stats-v2` (largest block, peakBufferedMembers). Retained
  *     state per block: at most maxBlockSize + 1 signatures plus constant bookkeeping.
  */
object BlockingKeyJob:
  val LevelKey = "scholarchain.hadoop.blockingLevel"

  def configure(job: Job, level: Int, inputs: Vector[Path], output: Path, reducers: Int): Unit =
    job.getConfiguration.setInt(LevelKey, level)
    job.setInputFormatClass(classOf[TextInputFormat])
    inputs.foreach(p => FileInputFormat.addInputPath(job, p))
    if level == 1 then job.setMapperClass(classOf[SignatureKeyMapper])
    else job.setMapperClass(classOf[FallbackKeyMapper])
    job.setReducerClass(classOf[BlockingPassReducer])
    JobSupport.configureShuffleAndOutputs(job, PipelineJob.blocking(level), output, reducers)

  def emit(
      key: BlockKey,
      ref: StableRef,
      line: String,
      context: Mapper[LongWritable, Text, Text, Text]#Context
  ): Unit =
    context.write(new Text(GroupedKey(key.render, ref.value)), new Text(line))

class SignatureKeyMapper extends CuratedLineMapper(PipelineJob.BlockingLevel1):
  override protected def mapRecord(
      record: CuratedRecord,
      loc: RawLocation,
      line: String,
      context: Mapper[LongWritable, Text, Text, Text]#Context
  ): Unit =
    record match
      case CuratedRecord.Signature(sig) =>
        BlockMechanics.keysOf(sig).keys.foreach { key =>
          if GroupedKey.hasNul(key.render) then
            out.reject(loc, Some(sig.ref.value), FindingCode.INVARIANT_VIOLATED, "key", "NUL")
          else
            out.counters.incName(BlockingCounters.keysEmitted(key.kind))
            val member = BlockingLines.keyMember(key, None, BlockingLines.memberOf(sig))
            BlockingKeyJob.emit(key, sig.ref, member, context)
        }
      case _ =>
        out.reject(loc, None, FindingCode.UNSUPPORTED_SCHEMA_VERSION, "$", "not a signature")

class FallbackKeyMapper extends Mapper[LongWritable, Text, Text, Text]:
  private var out: TaskOutputs = uninitialized
  private var tc: TaskConf = uninitialized
  private var level = 0
  private var inputPath: String = uninitialized

  override def setup(context: Mapper[LongWritable, Text, Text, Text]#Context): Unit =
    tc = TaskConf.read(context.getConfiguration)
    level = context.getConfiguration.getInt(BlockingKeyJob.LevelKey, 0)
    val job = PipelineJob.blocking(level)
    inputPath = tc.relative(context.getInputSplit.asInstanceOf[FileSplit].getPath)
    out = TaskOutputs(
      job,
      tc,
      new MultipleOutputs[Text, Text](context),
      TaskCounters(job, context),
      SourceType.SCHOLARCHAIN
    )
    out.counters.inc(CounterName.MAP_TASKS)

  override def map(
      key: LongWritable,
      value: Text,
      context: Mapper[LongWritable, Text, Text, Text]#Context
  ): Unit =
    val line = value.toString
    BlockingLines.readKeyMember(line) match
      case Left(err) =>
        out.counters.inc(CounterName.SCHEMA_FAILURE)
        val loc = RawLocation.ofText(inputPath, key.get, None, line, tc.limits.excerptChars)
        out.reject(loc, None, FindingCode.UNPARSEABLE_RECORD, "$", err)
      case Right(m) =>
        if m.key.level == level then
          out.counters.inc(CounterName.INPUT)
          out.counters.incName(BlockingCounters.keysEmitted(m.key.kind))
          val sig = BlockingLines.signatureOf(m.member, tc)
          BlockingKeyJob.emit(m.key, sig.ref, line, context)

  override def cleanup(context: Mapper[LongWritable, Text, Text, Text]#Context): Unit =
    out.close()

class BlockingPassReducer extends Reducer[Text, Text, NullWritable, Text]:
  private var tc: TaskConf = uninitialized
  private var out: TaskOutputs = uninitialized
  private var job: PipelineJob = uninitialized
  private var stats: BlockStats = BlockStats.Zero
  private var provenance: Provenance = uninitialized

  override def setup(context: Reducer[Text, Text, NullWritable, Text]#Context): Unit =
    tc = TaskConf.read(context.getConfiguration)
    job = PipelineJob.blocking(context.getConfiguration.getInt(BlockingKeyJob.LevelKey, 0))
    out = TaskOutputs(
      job,
      tc,
      new MultipleOutputs[NullWritable, Text](context),
      TaskCounters(job, context),
      SourceType.SCHOLARCHAIN
    )
    provenance = JobSupport.derivedProvenance(job, tc)
    out.counters.inc(CounterName.REDUCE_TASKS)

  override def reduce(
      key: Text,
      values: java.lang.Iterable[Text],
      context: Reducer[Text, Text, NullWritable, Text]#Context
  ): Unit =
    val rendered = GroupedKey.group(key.toString)
    val it = values.iterator()
    var streamer: Option[(BlockStreamer, MemberSink)] = None
    while it.hasNext do
      val m = BlockingLines
        .readKeyMember(it.next().toString)
        .fold(e => throw IllegalStateException(e), identity)
      val (s, _) = streamer.getOrElse {
        if m.key.render != rendered then
          throw IllegalStateException(s"key '$rendered' does not render as its parts")
        val sink = MemberSink(m.key)
        val created = BlockStreamer(
          m.key,
          tc.blockingVersion,
          tc.maxBlockSize,
          tc.coauthorContextMaxTeamSize,
          sink
        ) -> sink
        streamer = Some(created)
        created
      }
      if m.key != s.key then throw IllegalStateException(s"key '$rendered': mixed key parts")
      s.offer(BlockingLines.signatureOf(m.member, tc), m.parent)
    streamer.foreach((s, sink) => finish(s.key, rendered, s.finish(), sink))

  /** Writes one block's member lines as they stream, after the core Verifier accepted each one
    * (in-job self-check; any finding fails the task). The Verifier is given a PROVISIONAL block:
    * its blockId, blockingVersion, runId and provenance are final, but memberCount and
    * membersDigest are only known at the end of the stream, so the provisional count is unbounded
    * and the Verifier's finish() is not called here (the count and digest checks run over the
    * written files in the module tests). Retains only the Verifier's constant state.
    */
  private final class MemberSink(k: BlockKey) extends BlockStreamer.Sink:
    private val blockId = Blocking.blockId(k)
    private val verifier = CandidateBlockMembers.Verifier(
      CandidateBlock(
        blockId = blockId,
        blockingVersion = tc.blockingVersion,
        entityKind = BlockMechanics.entityKindOf(k.kind),
        kind = k.kind,
        level = k.level,
        renderedKey = k.render,
        status = BlockStatus.EMITTED,
        parentBlockId = None,
        memberCount = Long.MaxValue,
        membersDigest = "",
        eligiblePairCount = 0L,
        emittedPairCount = 0L,
        coveredPairCount = 0L,
        maxBlockSize = tc.maxBlockSize,
        runId = tc.runId,
        provenance = provenance
      )
    )
    var written = 0L

    def member(ordinal: Long, ref: StableRef): Unit =
      val m = CandidateBlockMember(blockId, ordinal, ref, tc.blockingVersion, tc.runId, provenance)
      val findings = verifier.accept(m)
      if findings.nonEmpty then
        throw IllegalStateException(
          s"block ${k.render}: member $ordinal: ${findings.mkString("; ")}"
        )
      out.writeRecord(Dataset.BlockMember, m)
      out.counters.inc(CounterName.BLOCK_MEMBERS_WRITTEN)
      written += 1

    def fallback(f: BlockKey, parent: BlockId, sig: CandidateSignature): Unit =
      out.write(
        Dataset.Fallback,
        BlockingLines.keyMember(f, Some(parent), BlockingLines.memberOf(sig))
      )

    def degenerateContext(): Unit = out.counters.inc(CounterName.DEGENERATE_COAUTHOR_CONTEXT)

  private def finish(
      k: BlockKey,
      rendered: String,
      r: BlockStreamer.Result,
      sink: MemberSink
  ): Unit =
    stats = BlockStats.peak(stats, r.peakBuffered.toLong)
    if sink.written != (if r.status.isDefined then r.memberCount else 0L) then
      throw IllegalStateException(s"block $rendered: ${sink.written} member lines written")
    val count = r.memberCount
    val parent = r.parent
    r.status match
      case None         => out.counters.inc(CounterName.BLOCK_SINGLETON)
      case Some(status) =>
        out.counters.incName(BlockingCounters.blockStatus(status.toString))
        val blockId = Blocking.blockId(k)
        var eligible = 0L
        var emitted = 0L
        var covered = 0L
        status match
          case BlockStatus.EMITTED =>
            val e = r.pairs.getOrElse(throw IllegalStateException(s"block $rendered: no pairs"))
            eligible = e.eligible
            covered = e.covered
            emitted = e.emitted.size.toLong
            out.counters.inc(CounterName.PAIR_INELIGIBLE, e.ineligible)
            out.counters.inc(CounterName.PAIR_SAME_WORK, e.sameWork)
            out.counters.inc(CounterName.PAIR_COVERED_BY_ID_GROUP, e.covered)
            e.emitted.foreach { (a, b) =>
              BlockMechanics.pairId(a, b).foreach { id =>
                out.write(
                  Dataset.Occurrence,
                  BlockingLines.occurrence(
                    id.value,
                    rendered,
                    BlockingLines.memberOf(a),
                    BlockingLines.memberOf(b)
                  )
                )
                out.counters.inc(CounterName.PAIR_OCCURRENCES)
              }
            }
          case BlockStatus.OVERSIZE_FALLBACK =>
            out.counters.incName(BlockingCounters.oversize(k.level))
          case BlockStatus.OVERSIZE_UNRESOLVED =>
            out.counters.incName(BlockingCounters.oversize(k.level))
            out.counters.inc(CounterName.BLOCK_OVERSIZE_UNRESOLVED)
          case BlockStatus.IDENTIFIER_GROUP =>
            if count > tc.maxBlockSize.toLong then
              out.counters.inc(CounterName.IDENTIFIER_GROUP_LARGE)
        val block = CandidateBlock(
          blockId = blockId,
          blockingVersion = tc.blockingVersion,
          entityKind = BlockMechanics.entityKindOf(k.kind),
          kind = k.kind,
          level = k.level,
          renderedKey = rendered,
          status = status,
          parentBlockId =
            if k.level >= 2 then parent.flatMap(p => BlockId.parse(p).toOption) else None,
          memberCount = count,
          membersDigest = r.membersDigest,
          eligiblePairCount = eligible,
          emittedPairCount = emitted,
          coveredPairCount = covered,
          maxBlockSize = tc.maxBlockSize,
          runId = tc.runId,
          provenance = provenance
        )
        out.writeRecord(Dataset.Block, block)
        out.counters.inc(CounterName.BLOCKS)
        stats = BlockStats.observe(stats, rendered, count)

  override def cleanup(context: Reducer[Text, Text, NullWritable, Text]#Context): Unit =
    out.writeRecord(Dataset.BlockStatsData, stats)
    out.close()

/** J06 CandidateJoinJob: pair occurrences of all blocking passes -> core MatchCandidate.
  *
  *   - input: the `pair-occurrence` datasets of the three passes;
  *   - map out: key `pairId`, value the occurrence line;
  *   - reduce: one MatchCandidate per pair ID: `blockKeys` = sorted distinct keys of every block
  *     that produced it (PAIR_DUPLICATE_MERGED for the extra occurrences), `blockIds` the core
  *     BlockId of each, features computed once by core `CandidateFeatures`, digests from the
  *     CandidateSignatures, `inputDigest` by the core formula. No score, threshold or decision.
  */
object CandidateJoinJob:
  def configure(job: Job, inputs: Vector[Path], output: Path, reducers: Int): Unit =
    job.setInputFormatClass(classOf[TextInputFormat])
    inputs.foreach(p => FileInputFormat.addInputPath(job, p))
    job.setMapperClass(classOf[OccurrenceMapper])
    job.setReducerClass(classOf[CandidateJoinReducer])
    JobSupport.configureShuffleAndOutputs(job, PipelineJob.CandidateJoin, output, reducers)

class OccurrenceMapper extends Mapper[LongWritable, Text, Text, Text]:
  private var out: TaskOutputs = uninitialized
  private var tc: TaskConf = uninitialized
  private var inputPath: String = uninitialized

  override def setup(context: Mapper[LongWritable, Text, Text, Text]#Context): Unit =
    tc = TaskConf.read(context.getConfiguration)
    inputPath = tc.relative(context.getInputSplit.asInstanceOf[FileSplit].getPath)
    out = TaskOutputs(
      PipelineJob.CandidateJoin,
      tc,
      new MultipleOutputs[Text, Text](context),
      TaskCounters(PipelineJob.CandidateJoin, context),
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
    BlockingLines.readOccurrence(line) match
      case Left(err) =>
        out.counters.inc(CounterName.SCHEMA_FAILURE)
        val loc = RawLocation.ofText(inputPath, key.get, None, line, tc.limits.excerptChars)
        out.reject(loc, None, FindingCode.UNPARSEABLE_RECORD, "$", err)
      case Right(o) => context.write(new Text(GroupedKey(o.pairId, o.blockKey)), new Text(line))

  override def cleanup(context: Mapper[LongWritable, Text, Text, Text]#Context): Unit =
    out.close()

class CandidateJoinReducer extends DerivedReducer(PipelineJob.CandidateJoin):
  override def reduce(
      key: Text,
      values: java.lang.Iterable[Text],
      context: Reducer[Text, Text, NullWritable, Text]#Context
  ): Unit =
    val it = values.iterator()
    val keys = Vector.newBuilder[String]
    var first: Option[BlockingLines.Occurrence] = None
    var n = 0L
    while it.hasNext do
      val o = BlockingLines
        .readOccurrence(it.next().toString)
        .fold(e => throw IllegalStateException(e), identity)
      if first.isEmpty then first = Some(o)
      keys += o.blockKey
      n += 1
    first.foreach { o =>
      val a = BlockingLines.signatureOf(o.a, tc)
      val b = BlockingLines.signatureOf(o.b, tc)
      val blockKeys = keys.result().distinct.sorted(using CodePointOrder.ordering)
      out.counters.inc(CounterName.PAIR_DUPLICATE_MERGED, n - 1)
      // no silent branch: every inconsistency fails the task loudly
      def defect(detail: String): Nothing =
        throw IllegalStateException(s"pair occurrence ${o.pairId}: $detail")
      val pairId = BlockMechanics.pairId(a, b).getOrElse(defect("self-pair"))
      if pairId.value != GroupedKey.group(key.toString) then
        defect(s"recomputed pair ID ${pairId.value} differs from the shuffle key")
      def kindOf(s: CandidateSignature) =
        s.researcher.map(_.refKind).orElse(s.work.map(_.refKind)).getOrElse(defect("no ref kind"))
      def sridOf(s: CandidateSignature) = s.researcher
        .map(_.sourceRecordId)
        .orElse(s.work.map(_.sourceRecordId))
        .getOrElse(defect("no source record ID"))
      val candidate = MatchCandidate(
        pairId = pairId,
        entityKind = a.entityKind,
        refA = a.ref,
        refB = b.ref,
        refKindA = kindOf(a),
        refKindB = kindOf(b),
        sourceRecordIdA = sridOf(a),
        sourceRecordIdB = sridOf(b),
        blockKeys = blockKeys,
        blockIds = blockKeys.map(BlockId.of(tc.blockingVersion, _)),
        features = BlockMechanics.features(a, b, tc.coauthorContextMaxTeamSize),
        blockingVersion = tc.blockingVersion,
        featureVersion = CandidateFeatures.Version,
        normalizeVersion = Normalize.Version,
        signatureDigestA = a.signatureDigest,
        signatureDigestB = b.signatureDigest,
        inputDigest = MatchCandidate.inputDigest(
          pairId,
          a.signatureDigest,
          b.signatureDigest,
          CandidateFeatures.Version
        ),
        datasetSnapshot = tc.snapshot,
        runId = tc.runId,
        provenance = JobSupport.derivedProvenance(PipelineJob.CandidateJoin, tc)
      )
      out.writeRecord(Dataset.Candidate, candidate)
      out.counters.inc(CounterName.PAIR_EMITTED)
    }

/** J06b MemberCoverageJob: signatures and candidates -> the refs with no candidate pair from any
  * block (`hadoop-member-without-candidates-v1`, counter MEMBER_WITHOUT_CANDIDATES).
  *
  *   - input: `candidate-signature` and `match-candidate`;
  *   - map out: key `ref`, value `S <entityKind> <refKind>` for a signature, `C` for each side of a
  *     candidate;
  *   - reduce: a ref with a signature and no candidate is reported.
  */
object MemberCoverageJob:
  def configure(job: Job, inputs: Vector[Path], output: Path, reducers: Int): Unit =
    job.setInputFormatClass(classOf[TextInputFormat])
    inputs.foreach(p => FileInputFormat.addInputPath(job, p))
    job.setMapperClass(classOf[MemberCoverageMapper])
    job.setReducerClass(classOf[MemberCoverageReducer])
    JobSupport.configureShuffleAndOutputs(job, PipelineJob.MemberCoverage, output, reducers)

class MemberCoverageMapper extends CuratedLineMapper(PipelineJob.MemberCoverage):
  override protected def mapRecord(
      record: CuratedRecord,
      loc: RawLocation,
      line: String,
      context: Mapper[LongWritable, Text, Text, Text]#Context
  ): Unit =
    record match
      case CuratedRecord.Signature(s) =>
        val refKind = s.researcher.map(_.refKind).orElse(s.work.map(_.refKind)).fold("")(_.toString)
        context.write(new Text(s.ref.value), new Text(s"S ${s.entityKind} $refKind"))
      case CuratedRecord.Candidate(c) =>
        context.write(new Text(c.refA.value), new Text("C"))
        context.write(new Text(c.refB.value), new Text("C"))
      case _ => ()

class MemberCoverageReducer extends DerivedReducer(PipelineJob.MemberCoverage):
  override def reduce(
      key: Text,
      values: java.lang.Iterable[Text],
      context: Reducer[Text, Text, NullWritable, Text]#Context
  ): Unit =
    var signature: Option[Array[String]] = None
    var covered = false
    val it = values.iterator()
    while it.hasNext do
      val v = it.next().toString
      if v == "C" then covered = true
      else if v.startsWith("S ") && signature.isEmpty then signature = Some(v.split(' '))
    signature.foreach { parts =>
      if !covered then
        out.counters.inc(CounterName.MEMBER_WITHOUT_CANDIDATES)
        out.writeRecord(
          Dataset.Uncovered,
          MemberWithoutCandidates(
            key.toString,
            parts.lift(1).getOrElse(""),
            parts.lift(2).getOrElse(""),
            tc.runId
          )
        )
    }
