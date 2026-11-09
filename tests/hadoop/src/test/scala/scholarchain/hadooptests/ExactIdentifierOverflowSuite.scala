package scholarchain.hadooptests

import java.nio.charset.StandardCharsets.UTF_8
import java.nio.file.Files

import scala.util.Try

import scholarchain.core.json.Wire
import scholarchain.core.model.ExactIdentifierGroup
import scholarchain.hadoop.format.ExactGroupStats
import scholarchain.hadoop.pipeline.{Dataset, DblpXmlSeed, PipelineJob, PipelineResult}
import scholarchain.hadoop.pipeline.SourceSeed
import scholarchain.hadooptests.HtSupport.partLines

// Exact-identifier groups far above maxIdentifierGroupMembers (SYNTHETIC DBLP XML plus one
// SYNTHETIC ORCID person record; not real data). The ORCID iDs are synthetic, checksum-valid
// values of the form 0000-0000-0000-00NC, computed by hand with ISO 7064 MOD 11-2:
//   ...0001 -> X, ...0002 -> 8, ...0003 -> 6, ...0004 -> 4, ...0005 -> 2.
// Expected groups are derived by hand from the ExactIdentifierGroup scaladoc (status from ALL
// members, precedence CONFLICT > DUPLICATE > CROSS_SOURCE > UNIQUE; members distinct, the
// memberLimit code-point-smallest listed; truncated iff memberCount > listed), never from code.
// Ref order used: "dblp:" < "mention:" < "orcid-record:", and within mentions the zero-padded
// keys sort numerically; a shorter ref sorts before any ref it prefixes.
class ExactIdentifierOverflowSuite extends BoundedSuite:

  private val O1 = "0000-0000-0000-001X"
  private val O2 = "0000-0000-0000-0028"
  private val O3 = "0000-0000-0000-0036"
  private val O4 = "0000-0000-0000-0044"
  private val O5 = "0000-0000-0000-0052"
  private val D2 = "10.9999/boundary.2"
  private val D3 = "10.9999/boundary.3"
  private val D4 = "10.9999/repeat.4"
  private val DLate = "10.9999/late.1"
  private val N = 2000

  private def pad(i: Int): String = f"$i%04d"
  private def mention(key: String, pos: Int): String = s"mention:dblp:$key#$pos"

  private var titles = 0

  // One DBLP record: authors with optional ORCID attributes, DOIs as ee links (in order).
  private def rec(
      key: String,
      authors: Seq[(String, Option[String])],
      dois: Seq[String]
  ): String =
    titles += 1
    val as = authors.map { (name, orcid) =>
      orcid.fold(s"<author>$name</author>")(o => s"""<author orcid="$o">$name</author>""")
    }
    Vector(
      s"""<article key="$key">""",
      as.mkString,
      s"<title>Topic Item$titles Study.</title><year>2020</year>",
      dois.map(d => s"<ee>https://doi.org/$d</ee>").mkString,
      "</article>"
    ).mkString

  private def xml(records: Vector[String]): Array[Byte] =
    val b = DocBuilder(UTF_8)
    b.text(Synth.prolog("UTF-8"))
    b.text("\n")
    records.zipWithIndex.foreach((r, i) => b.record(s"r$i", r))
    b.text(Synth.Epilog)
    b.result

  private val mainRecords: Vector[String] =
    (1 to N).toVector.map(i => rec(s"a/${pad(i)}", Seq((s"Ann A$i", Some(O1))), Nil)) ++
      (1 to N).toVector.map(i => rec(s"b/${pad(i)}", Seq((s"Bea B$i", Some(O2))), Nil)) ++
      Vector(rec("zz/1", Seq(("Cy Zone", Some(O2)), ("Di Zone", Some(O2))), Nil)) ++
      (1 to N).toVector.map(i => rec(s"c/${pad(i)}", Seq((s"Cal C$i", Some(O3))), Nil)) ++
      Vector(
        rec("g/x", Seq(("Gus Nest", Some(O4))), Nil),
        rec("g/x#1", Seq(("Gil Nest", Some(O4))), Nil),
        rec("g/x#1#1", Seq(("Gia Nest", Some(O4))), Nil),
        rec("h/y", Seq(("Hal Deep", Some(O5))), Nil),
        rec("h/y#2", Seq(("Hob Deep", Some(O5)), ("Hue Deep", Some(O5))), Nil),
        rec("d/1", Seq(("Dot Rep", None)), Seq(D4, D4)),
        rec("e/1", Seq(("Eli One", None)), Seq(D2)),
        rec("e/2", Seq(("Eli Two", None)), Seq(D2)),
        rec("e/3", Seq(("Eli Three", None)), Seq(D2, D2)),
        rec("e/4", Seq(("Eli Four", None)), Seq(D2)),
        rec("f/1", Seq(("Fay One", None)), Seq(D3)),
        rec("f/2", Seq(("Fay Two", None)), Seq(D3)),
        rec("f/3", Seq(("Fay Three", None)), Seq(D3, D3))
      )

  // The ORCID person record of O1, in the shape of the committed minimised ORCID sample.
  private def orcidEnvelope: Array[Byte] =
    val person = ujson.Obj(
      "employments" -> ujson.Arr(),
      "name" -> ujson.Obj(
        "credit_name" -> ujson.Null,
        "family_name" -> ujson.Str("Person"),
        "given_names" -> ujson.Str("Syn")
      ),
      "orcid" -> ujson.Str(O1),
      "work_dois" -> ujson.Arr()
    )
    val doc = ujson.Obj(
      "_note" -> ujson.Str("SYNTHETIC test record, not ORCID data"),
      "records" -> ujson.Arr(person)
    )
    ujson.write(doc).getBytes(UTF_8)

  private lazy val main: Try[PipelineResult] = Try {
    val in = HtSupport.writeInput("ids.xml", xml(mainRecords), None)
    val orcid = in.root.resolve("orcid.json")
    Files.write(orcid, orcidEnvelope)
    val l = HtSupport.limits(65536, 2, None, maxIdentifierGroupMembers = 3)
    val s = HtSupport.settings(100, 500, l)
    val seed = DblpXmlSeed(in.root, in.file, "dblp-synthetic-ids", 2026, UTF_8, None)
    val sources = SourceSeed(in.root, orcid = Some((orcid, "orcid-synthetic-ids")))
    val out = HtSupport.newTempDir("ht-out-ids-")
    HtSupport.runFull(s, seed, Some(sources), out, HtSupport.RunE, HtSupport.RunF)
  }

  // Late DUPLICATE: a work-level group can only exceed the limit without already being a
  // duplicate when the limit is tiny, so this run uses maxIdentifierGroupMembers = 1.
  private lazy val tiny: Try[PipelineResult] = Try {
    val records = Vector(
      rec("k/1", Seq(("Kai Early", None)), Seq(DLate)),
      rec("zk/1", Seq(("Kim Late", None)), Seq(DLate))
    )
    val in = HtSupport.writeInput("tiny.xml", xml(records), None)
    val l = HtSupport.limits(65536, 2, None, maxIdentifierGroupMembers = 1)
    val s = HtSupport.settings(100, 500, l)
    val seed = DblpXmlSeed(in.root, in.file, "dblp-synthetic-ids1", 2026, UTF_8, None)
    val out = HtSupport.newTempDir("ht-out-ids1-")
    HtSupport.runFull(s, seed, None, out, HtSupport.RunG, HtSupport.RunH)
  }

  private def groups(r: PipelineResult): Map[(String, String), ExactIdentifierGroup] =
    partLines(r.datasetDir(PipelineJob.ExactIdentifier, Dataset.ExactGroup))
      .map(l => Wire.decode[ExactIdentifierGroup](l).fold(f => fail(f.mkString), identity))
      .map(g => (g.scheme.toString, g.normalizedValue) -> g)
      .toMap

  // (memberCount, listed members, truncated, sources, status)
  private type Expect = (Long, Vector[String], Boolean, Vector[String], String)

  private def view(g: ExactIdentifierGroup): Expect =
    (
      g.memberCount,
      g.members.map(_.value),
      g.truncated,
      g.sources.map(_.toString),
      g.status.toString
    )

  private def first3(prefix: String): Vector[String] =
    (1 to 3).map(i => mention(s"$prefix/${pad(i)}", 1)).toVector

  private val expectedMain: Map[(String, String), Expect] = Map(
    (("ORCID", O1), (N + 1L, first3("a"), true, Vector("DBLP", "ORCID"), "CROSS_SOURCE")),
    (("ORCID", O2), (N + 2L, first3("b"), true, Vector("DBLP"), "CONFLICT")),
    (("ORCID", O3), (N.toLong, first3("c"), true, Vector("DBLP"), "UNIQUE")),
    (
      ("ORCID", O4),
      (
        3L,
        Vector(mention("g/x", 1), mention("g/x#1", 1), mention("g/x#1#1", 1)),
        false,
        Vector("DBLP"),
        "UNIQUE"
      )
    ),
    (
      ("ORCID", O5),
      (
        3L,
        Vector(mention("h/y", 1), mention("h/y#2", 1), mention("h/y#2", 2)),
        false,
        Vector("DBLP"),
        "CONFLICT"
      )
    ),
    (
      ("DOI", D2),
      (4L, Vector("dblp:e/1", "dblp:e/2", "dblp:e/3"), true, Vector("DBLP"), "DUPLICATE")
    ),
    (
      ("DOI", D3),
      (3L, Vector("dblp:f/1", "dblp:f/2", "dblp:f/3"), false, Vector("DBLP"), "DUPLICATE")
    ),
    (("DOI", D4), (1L, Vector("dblp:d/1"), false, Vector("DBLP"), "UNIQUE"))
  )

  bounded("late members decide the status; exact counts; smallest refs listed; truncation"):
    val gs = groups(main.get)
    assertEquals(gs.keySet, expectedMain.keySet)
    expectedMain.foreach((k, e) => assertEquals(view(gs(k)), e, k.toString))

  bounded("repeated occurrences count once, also exactly at the prefix boundary"):
    val gs = groups(main.get)
    // d/1 lists D4 twice: one member, not truncated
    assertEquals((gs(("DOI", D4)).memberCount, gs(("DOI", D4)).truncated), (1L, false))
    // f/3 (the last listed member) lists D3 twice: 3 members, NOT truncated at limit 3
    assertEquals((gs(("DOI", D3)).memberCount, gs(("DOI", D3)).truncated), (3L, false))
    // e/3 (the last listed member) lists D2 twice, then e/4 follows: 4 members, truncated
    assertEquals((gs(("DOI", D2)).memberCount, gs(("DOI", D2)).truncated), (4L, true))

  bounded("J03 counters agree with the hand-derived groups"):
    val o = main.get.job(PipelineJob.ExactIdentifier)
    assertEquals(o.countName("IDENTIFIER_GROUPS"), 8L)
    // truncated groups: O1, O2, O3 and D2
    assertEquals(o.countName("IDENTIFIER_GROUP_LARGE"), 4L)
    assertEquals(o.countName("CONFLICT"), 2L)
    assertEquals(o.countName("DUPLICATE"), 2L)
    assertEquals(o.countName("MISSING_KEY"), 0L)
    // hand sum of memberCounts: 2001 + 2002 + 2000 + 3 + 3 + 4 + 3 + 1
    assertEquals(o.countName("IDENTIFIER_GROUP_MEMBERS"), 6017L)

  // Bounded buffering (hadoop-exact-group-stats-v1). Hand-derived: every group with 3 or more
  // members retains exactly the limit, so the peak retained is 3; the open author-record prefix
  // stack is deepest for O4, whose refs nest three record prefixes (g/x#, g/x#1#, g/x#1#1#),
  // so peakOpenRecords is 3 (O5 reaches 2, every other group 1 or 0); the largest group is O2.
  bounded("J03 buffering: retained members bounded by the limit, open records by nesting"):
    val r = main.get
    val lines = partLines(r.datasetDir(PipelineJob.ExactIdentifier, Dataset.ExactGroupStatsData))
    val stats =
      lines.map(l => Wire.decode[ExactGroupStats](l).fold(f => fail(f.mkString), identity))
    assert(stats.nonEmpty, "no exact-group-stats lines")
    // test-engineer's own merge: sum of groups, maxima otherwise
    val own = ExactGroupStats(
      stats.map(_.groups).sum,
      stats.map(_.peakRetainedMembers).max,
      stats.map(_.peakOpenRecords).max,
      stats.map(_.largestGroupMemberCount).max
    )
    assertEquals(own, ExactGroupStats(8L, 3L, 3L, 2002L))
    assertEquals(r.groupStats, own)
    assert(own.peakRetainedMembers <= 3L, "retained more than maxIdentifierGroupMembers")

  bounded("a late second record of the same source makes the group DUPLICATE (limit 1)"):
    val gs = groups(tiny.get)
    assertEquals(
      view(gs(("DOI", DLate))),
      (2L, Vector("dblp:k/1"), true, Vector("DBLP"), "DUPLICATE")
    )
    // limit 1: one retained ref; a DOI group of records holds no author-record prefix
    assertEquals(tiny.get.groupStats, ExactGroupStats(1L, 1L, 0L, 2L))
    val o = tiny.get.job(PipelineJob.ExactIdentifier)
    assertEquals(o.countName("IDENTIFIER_GROUP_MEMBERS"), 2L)
