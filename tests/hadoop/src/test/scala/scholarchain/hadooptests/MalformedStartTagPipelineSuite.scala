package scholarchain.hadooptests

import java.nio.charset.StandardCharsets.UTF_8

import scala.util.Try

import scholarchain.core.json.Wire
import scholarchain.core.model.WorkRecord
import scholarchain.hadoop.format.HadoopReject
import scholarchain.hadoop.pipeline.{CounterName, Dataset, PipelineJob, PipelineResult}
import scholarchain.hadooptests.HtSupport.partLines

// The malformed-start-tag document (MalformedStartTags, SYNTHETIC) through J01 with 1 reducer and
// 1 split, and with 2 reducers and many splits (128-byte splits). Hand expectations, the same
// for both: the 6 well-formed records are accepted exactly once (no duplicate, no conflict);
// the 4 malformed chunks are rejected at their generator offsets (3 truncated records and the
// complete but unparseable x/3, all UNPARSEABLE_RECORD); 10 input chunks in total.
class MalformedStartTagPipelineSuite extends BoundedSuite:

  private val m = MalformedStartTags.fixture
  private val J01 = PipelineJob.DblpXmlExtract

  private def execute(reducers: Int, split: Option[Long], tag: String): PipelineResult =
    val in = HtSupport.writeInput(s"$tag.xml", m.doc, None)
    val s = HtSupport.settings(100, 500, HtSupport.limits(8192, reducers, split))
    val out = HtSupport.newTempDir(s"ht-out-$tag-")
    HtSupport.runXml(in, s"dblp-synthetic-$tag", UTF_8, s, HtSupport.RunA, out)

  private lazy val single: Try[PipelineResult] = Try(execute(1, None, "mst1"))
  private lazy val many: Try[PipelineResult] = Try(execute(2, Some(128L), "mst2"))

  private def check(r: PipelineResult): Unit =
    val works = partLines(r.dataset(J01, Dataset.Work).path)
      .map(l => Wire.decode[WorkRecord](l).fold(f => fail(f.mkString), identity))
    assertEquals(works.map(_.workId.value).sorted, MalformedStartTags.GoodKeys.map("dblp:" + _))
    val o = r.job(J01)
    assertEquals(o.count(CounterName.INPUT), 10L)
    assertEquals(o.count(CounterName.ACCEPTED), 6L)
    assertEquals(o.count(CounterName.DUPLICATE), 0L)
    assertEquals(o.count(CounterName.CONFLICT), 0L)
    // x/1 and both x/2 chunks are truncated records; x/3 is a complete record the parser rejects
    assertEquals(o.count(CounterName.TRUNCATED_RECORD), 3L)
    assertEquals(o.count(CounterName.REJECTED), 4L)
    assertEquals(o.rejectCount("UNPARSEABLE_RECORD"), 4L)
    val rejects = partLines(r.dataset(J01, Dataset.Reject).path)
      .map(l => Wire.decode[HadoopReject](l).fold(f => fail(f.mkString), identity))
    assertEquals(
      rejects.map(x => (x.byteOffset, x.rawLength, x.rawSha256)).sorted,
      m.malformed.map(t => (t._2, t._3, t._4)).sorted
    )
    assert(rejects.forall(_.findings.map(_.code.toString) == Vector("UNPARSEABLE_RECORD")))

  bounded("1 reducer, 1 split: later records accepted exactly once, malformed ones truncated"):
    assertEquals(single.get.job(J01).count(CounterName.MAP_TASKS), 1L)
    check(single.get)

  bounded("2 reducers, 128-byte splits: later records accepted exactly once at every split"):
    assert(many.get.job(J01).count(CounterName.MAP_TASKS) > 2L, "expected many splits")
    check(many.get)
