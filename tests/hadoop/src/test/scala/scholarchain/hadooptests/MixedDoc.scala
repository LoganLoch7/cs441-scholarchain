package scholarchain.hadooptests

import java.nio.charset.StandardCharsets.UTF_8

import scholarchain.hadooptests.HtSupport.str
import scholarchain.hadooptests.Synth.{article, articleNoYear}

// SYNTHETIC mixed-defect DBLP-shaped document (UTF-8), shared by XmlPipelineSuite and
// DeterminismSuite. Every expectation about it is written by hand in those suites; the spans
// recorded here give the exact byte location of each record.
object MixedDoc:
  val Snapshot = "dblp-synthetic-m"
  val FileName = "m.xml"

  val Mueller: String = "M" + str(0xfc) + "ller"
  val NfcName: String = "Jos" + str(0xe9) + " Garc" + str(0xed) + "a"
  val NfdName: String = "Jose" + str(0x301) + " Garci" + str(0x301) + "a"
  val NormJoseGarcia: String = "jos" + str(0xe9) + " garc" + str(0xed) + "a"
  val NfdKey: String = "m/Jose" + str(0x301)
  val FrakturTitle: String = "Fraktur " + str(0x1d518) + " and emoji " + str(0x1f600) + " test"
  val NormFrakturTitle: String = "fraktur " + str(0x1d518) + " and emoji test"
  val Hebrew: String = str(0x5d3, 0x5d5, 0x5d3, 0x20, 0x5db, 0x5d4, 0x5df)
  val HebrewRlm: String = Hebrew + str(0x200f)

  final case class Built(doc: Array[Byte], spans: DocBuilder)

  def build(): Built =
    val b = DocBuilder(UTF_8)
    b.text(Synth.prolog("UTF-8"))
    b.text("\n")
    b.record(
      "m1",
      Vector(
        """<article key="m/1" mdate="2020-01-01">""",
        """<author orcid="0000-0002-1825-0097">M&uuml;ller</author><author>Bo Chen</author>""",
        "<title>On <i>k</i>-Means\n  Clustering <sub>2</sub>.</title><year>2021</year>",
        "<ee>https://doi.org/10.1145/ABC.123</ee><ee>https://doi.org/10.1145/XYZ.9</ee>",
        "</article>"
      ).mkString
    )
    b.record("m2", articleNoYear("m/2", Seq("Ann Two"), "No Year."))
    b.record("m3", article("m/3", Seq("Ann Three"), "Malformed Year.", "20x3"))
    b.record("m4", article("m/4", Seq("Ann Four"), "Implausible Year.", "1800"))
    b.record(
      "m5",
      Vector(
        """<article key="m/5"><author>Ann Five</author><title>Bad DOI.</title>""",
        "<year>2021</year><ee>https://doi.org/11589/246923</ee></article>"
      ).mkString
    )
    b.record(
      "m6",
      Vector(
        """<article key="m/6"><author orcid="0000-0002-1825-0098">Ann Six</author>""",
        "<title>Bad ORCID.</title><year>2021</year></article>"
      ).mkString
    )
    b.record(
      "m7",
      Vector(
        """<proceedings key="m/7"><editor>Ed Itor</editor>""",
        "<title>Proceedings Seven.</title><year>2021</year></proceedings>"
      ).mkString
    )
    b.record("m8", article("m/8", Seq(NfcName), "Composed Name.", "2021"))
    b.record("m9", article("m/9", Seq(NfdName), "Decomposed Name.", "2021"))
    b.record("m10", article("m/10", Seq("Ann Ten"), FrakturTitle, "2021"))
    b.record("m11", article("m/11", Seq(HebrewRlm), "Right To Left.", "2021"))
    b.record("m12a", article("m/12", Seq("Dup Author"), "Duplicate.", "2021"))
    b.record("m12b", article("m/12", Seq("Dup Author"), "Duplicate.", "2021"))
    b.record("m13a", article("m/13", Seq("Con Author"), "Conflict A.", "2021"))
    b.record("m13b", article("m/13", Seq("Con Author"), "Conflict B.", "2021"))
    b.record(
      "m14",
      """<article mdate="2020-01-01"><author>No Key</author><title>No Key.</title></article>"""
    )
    b.record("m15", article("m/15", Seq("Ann Fifteen"), "  ", "2021"))
    b.record("m16", article("m/16", Seq("X One", " ", "Y Three"), "Blank Author.", "2021"))
    b.record("m17", article("m/17", Seq("Ann Seventeen"), "Entity &nosuch; here.", "2021"))
    b.record("m18", article(NfdKey, Seq("Ann Eighteen"), "Decomposed Key.", "2021"))
    b.record(
      "m19",
      """<www key="homepages/m19"><author>Home Person</author><title>Home</title></www>"""
    )
    b.text("stray text\n")
    b.record(
      "m20",
      """<article key="m/20"><author>Trunc Author</author><title>Truncated.</title>"""
    )
    b.record("m21", article("m/21", Seq("Ann TwentyOne"), "After Truncation.", "2021"))
    b.record(
      "m22",
      Vector(
        """<article key="m/22"><author>Ann TwentyTwo</author>""",
        """<title>t<!ENTITY e "x"></title><year>2021</year></article>"""
      ).mkString
    )
    b.record("m23", article("m/23", Seq("Ann TwentyThree"), "x" * 9000, "2021"))
    b.text(Synth.Epilog)
    Built(b.result, b)
