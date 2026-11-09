package scholarchain.hadoop.pipeline

import java.nio.charset.StandardCharsets.UTF_8
import java.nio.file.Files

import scholarchain.core.enums.IdentifierScheme
import scholarchain.core.json.Wire
import scholarchain.core.model.{ExactGroupStatus, ExactIdentifierGroup}
import scholarchain.core.provenance.RunManifest
import scholarchain.hadoop.TestSupport

/** J03 streams each identifier group through the core Aggregator in bounded memory.
  *
  * GENERATED input, expected values by hand: 300 works `journals/gen/G0000` .. `G0299`, each by
  * "Ann Alpha" (ORCID A, position 1) and "Bob Beta" (ORCID B, position 2); the LAST work also has
  * "Bob Beta 0002" with ORCID B at position 3. maxIdentifierGroupMembers = 5.
  *   - group A: 300 mentions `G<i>#1`, all different works: UNIQUE, memberCount 300, truncated;
  *   - group B: 301 mentions; the last two (`G0299#2`, `G0299#3`) share a work, so the status flips
  *     to CONFLICT at member 301, far beyond the 5 retained refs;
  *   - retained refs never exceed 5; one author-record prefix is open at a time.
  */
class ExactGroupStreamingSuite extends BoundedSuite:
  private val OrcidA = "0000-0001-5109-3700"
  private val OrcidB = "0000-0002-1694-233X"
  private val Limit = 5
  private val N = 300

  private def xml: String =
    val records = (0 until N).map { i =>
      val extra =
        if i == N - 1 then s"""<author orcid="$OrcidB">Bob Beta 0002</author>""" else ""
      f"""<article key="journals/gen/G$i%04d"><title>Streamed $i%04d topic.</title>""" +
        s"""<year>2020</year><author orcid="$OrcidA">Ann Alpha</author>""" +
        s"""<author orcid="$OrcidB">Bob Beta</author>$extra</article>"""
    }
    "<?xml version=\"1.0\" encoding=\"UTF-8\"?>\n" + Generated.Label + "\n<dblp>\n" +
      records.mkString("\n") + "\n</dblp>\n"

  private lazy val result: PipelineResult =
    val (root, file) = Generated.write("groups-", "groups.xml", xml)
    val seed = PipelineFixtures.xmlSeed(root, file, "synthetic-groups", UTF_8, withDtd = false)
    val settings = PipelineFixtures.withLimits(_.copy(maxIdentifierGroupMembers = Limit))
    PipelineFixtures.run(seed, TestSupport.tempDir("groups-out-"), settings)

  private def groups: Vector[ExactIdentifierGroup] =
    PipelineFixtures
      .lines(result, PipelineJob.ExactIdentifier, Dataset.ExactGroup)
      .map(l => Wire.decode[ExactIdentifierGroup](l).fold(f => fail(f.mkString), identity))

  private def orcid(value: String): ExactIdentifierGroup =
    val g =
      groups.filter(g => g.scheme == IdentifierScheme.ORCID && g.normalizedValue.contains(value))
    assertEquals(g.size, 1, s"one group for $value")
    g.head

  test("N >> memberLimit: exact count, first refs in code-point order, truncated, UNIQUE"):
    val a = orcid(OrcidA)
    assertEquals(a.memberCount, N.toLong)
    assertEquals(
      a.members.map(_.value),
      (0 until Limit).map(i => f"mention:dblp:journals/gen/G$i%04d#1").toVector
    )
    assert(a.truncated)
    assertEquals(a.status, ExactGroupStatus.UNIQUE)

  test("a late flip beyond the retained prefix still sets CONFLICT"):
    val b = orcid(OrcidB)
    assertEquals(b.memberCount, N.toLong + 1)
    assertEquals(b.members.size, Limit)
    assertEquals(b.members.head.value, "mention:dblp:journals/gen/G0000#2")
    assert(b.truncated)
    assertEquals(b.status, ExactGroupStatus.CONFLICT, "the only shared work is the last one")

  test("bounded buffering: peaks in the merged stats, report and counters"):
    val s = result.groupStats
    assertEquals(s.peakRetainedMembers, Limit.toLong, "never more than memberLimit refs retained")
    assertEquals(s.peakOpenRecords, 1L, "one author record open at a time")
    assertEquals(s.largestGroupMemberCount, N.toLong + 1)
    assertEquals(s.groups, groups.size.toLong)
    val j = result.job(PipelineJob.ExactIdentifier)
    assertEquals(j.count(CounterName.IDENTIFIER_GROUP_MEMBERS), groups.map(_.memberCount).sum)
    assertEquals(j.count(CounterName.IDENTIFIER_GROUP_LARGE), 2L)
    val report = ujson.read(Files.readString(result.derived.layout.reportFile))
    assertEquals(report("maxima")("peakRetainedGroupMembers").num.toLong, Limit.toLong)
    assertEquals(report("maxima")("peakOpenRecords").num.toLong, 1L)
    val manifest = Wire
      .decode[RunManifest](Files.readString(result.derived.layout.manifestFile).trim)
      .fold(f => fail(f.mkString), identity)
    assert(manifest.outputSchemaVersions.contains("hadoop-exact-group-stats-v1"))
