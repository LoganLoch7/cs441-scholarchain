package scholarchain.hadooptests

import java.nio.charset.StandardCharsets.{ISO_8859_1, UTF_8}
import java.nio.file.{Files, Path}

import scholarchain.core.json.Wire
import scholarchain.core.model.WorkRecord
import scholarchain.core.provenance.RunManifest
import scholarchain.hadoop.format.HadoopReject
import scholarchain.hadoop.pipeline.{CounterName, Dataset, OutputLayout, PipelineException}
import scholarchain.hadoop.pipeline.{PipelineJob, PipelineResult}
import scholarchain.hadooptests.HtSupport.{partLines, str}

// Whole-pipeline charset and hostile-prolog behaviour (SYNTHETIC inputs). ISO-8859-1 is NOT
// assumed: each input declares and is configured with its own charset. External entities and
// DTDs are never retrieved (file canary, loopback closed port 9).
class EncodingHostilePipelineSuite extends BoundedSuite:

  private val J01 = PipelineJob.DblpXmlExtract
  private val Mueller: String = "M" + str(0xfc) + "ller"
  private val Cafe: String = "Caf" + str(0xe9) + " Theory."
  private val AnnNbsp: String = "Ann" + str(0xa0) + "Lee"

  private def settings(size: Int) =
    HtSupport.settings(100, 500, HtSupport.limits(8192, 2, HtSupport.halfSplit(size)))

  private def works(r: PipelineResult): Map[String, WorkRecord] =
    partLines(r.dataset(J01, Dataset.Work).path)
      .map(l => Wire.decode[WorkRecord](l).fold(f => fail(f.mkString), identity))
      .map(w => w.workId.value -> w)
      .toMap

  private def rejects(r: PipelineResult): Vector[HadoopReject] =
    partLines(r.dataset(J01, Dataset.Reject).path)
      .map(l => Wire.decode[HadoopReject](l).fold(f => fail(f.mkString), identity))

  private def latin1Doc: Array[Byte] =
    val b = DocBuilder(ISO_8859_1)
    b.text(Synth.prolog("ISO-8859-1"))
    b.text("\n")
    b.record("l1", Synth.article("l/1", Seq(Mueller), Cafe, "2020"))
    b.record("l2", Synth.article("l/2", Seq("&uuml;ber Alles"), "Entity.", "2020"))
    b.record("l3", Synth.article("l/3", Seq(AnnNbsp), "No-break space.", "2020"))
    b.text(Synth.Epilog)
    b.result

  bounded("ISO-8859-1 input: bytes decode with the declared charset; recorded in the manifest"):
    val doc = latin1Doc
    assertEquals(HtSupport.hex(HtSupport.slice(doc, doc.indexOf(0xfc.toByte).toLong, 1)), "fc")
    val in = HtSupport.writeInput("l.xml", doc, Some(Synth.EntityDtd.getBytes(UTF_8)))
    val out = HtSupport.newTempDir("ht-out-l-")
    val s = settings(doc.length)
    val r = HtSupport.runXml(in, "dblp-synthetic-l", ISO_8859_1, s, HtSupport.RunA, out)
    val w = works(r)
    assertEquals(w.keySet, Set("dblp:l/1", "dblp:l/2", "dblp:l/3"))
    assertEquals(w("dblp:l/1").authors.map(_.name), Vector(Mueller))
    assertEquals(w("dblp:l/1").authors.map(_.normalizedName), Vector("m" + str(0xfc) + "ller"))
    assertEquals(w("dblp:l/1").title, Cafe)
    assertEquals(w("dblp:l/1").normalizedTitle, "caf" + str(0xe9) + " theory")
    assertEquals(w("dblp:l/2").authors.map(_.name), Vector(str(0xfc) + "ber Alles"))
    assertEquals(w("dblp:l/3").authors.map(_.name), Vector(AnnNbsp))
    assertEquals(w("dblp:l/3").authors.map(_.normalizedName), Vector("ann lee"))
    val manifest = Wire
      .decode[RunManifest](Files.readString(r.layout.manifestFile, UTF_8).trim)
      .fold(f => fail(f.mkString), identity)
    assertEquals(manifest.parameters.get("input.dblp.charset"), Some("ISO-8859-1"))
    assertEquals(manifest.runId, HtSupport.RunA)

  bounded("an input whose declaration differs from the configured charset is refused, no run dir"):
    val doc = latin1Doc
    val in = HtSupport.writeInput("l.xml", doc, Some(Synth.EntityDtd.getBytes(UTF_8)))
    val out = HtSupport.newTempDir("ht-out-lw-")
    intercept[PipelineException](
      HtSupport.runXml(in, "dblp-synthetic-l", UTF_8, settings(doc.length), HtSupport.RunB, out)
    )
    val runRoot = OutputLayout(out, "dblp-synthetic-l", HtSupport.RunB).runRoot
    assert(!Files.exists(runRoot), s"$runRoot was created")

  bounded("UTF-8 input with an invalid byte: only that record is rejected, with its charset"):
    val b = DocBuilder(UTF_8)
    b.text(Synth.prolog("UTF-8"))
    b.text("\n")
    b.record("u1", Synth.article("u/1", Seq(Mueller), "Valid UTF-8.", "2020"))
    val bad = b.markBytes(
      "u2",
      Array.concat(
        """<article key="u/2"><author>M""".getBytes(UTF_8),
        Array(0xfc.toByte),
        "ller</author><title>Latin-1 byte.</title><year>2020</year></article>".getBytes(UTF_8)
      )
    )
    b.text("\n")
    b.text(Synth.Epilog)
    val doc = b.result
    val in = HtSupport.writeInput("u.xml", doc, None)
    val out = HtSupport.newTempDir("ht-out-u-")
    val s = settings(doc.length)
    val r = HtSupport.runXml(in, "dblp-synthetic-u", UTF_8, s, HtSupport.RunA, out)
    assertEquals(works(r).keySet, Set("dblp:u/1"))
    val rs = rejects(r)
    assertEquals(rs.map(x => (x.byteOffset, x.rawLength)), Vector((bad.offset, bad.length)))
    assertEquals(rs.map(_.findings.map(_.code.toString)), Vector(Vector("UNPARSEABLE_RECORD")))
    assertEquals(rs.map(_.charset), Vector(Some("UTF-8")))

  bounded("an internal DTD subset (billion laughs) is refused before any output is written"):
    val prolog = Vector(
      "<?xml version=\"1.0\" encoding=\"UTF-8\"?>\n",
      "<!DOCTYPE dblp [<!ENTITY l0 \"lol\"><!ENTITY l1 \"&l0;&l0;&l0;&l0;&l0;&l0;\">]>\n",
      "<dblp>\n"
    ).mkString
    val text = Vector(prolog, Synth.article("b/1", Seq("A"), "&l1;", "2020"), "\n", Synth.Epilog)
    val doc = text.mkString.getBytes(UTF_8)
    val in = HtSupport.writeInput("b.xml", doc, None)
    val out = HtSupport.newTempDir("ht-out-b-")
    val t0 = System.nanoTime()
    intercept[PipelineException](
      HtSupport.runXml(in, "dblp-synthetic-b", UTF_8, settings(doc.length), HtSupport.RunA, out)
    )
    assert((System.nanoTime() - t0) / 1e9 < 30.0, "refusal took too long")
    assert(!Files.exists(OutputLayout(out, "dblp-synthetic-b", HtSupport.RunA).runRoot))

  private def systemIdRun(systemId: String, label: String): (PipelineResult, Path) =
    val prolog = Vector(
      "<?xml version=\"1.0\" encoding=\"UTF-8\"?>\n",
      s"""<!DOCTYPE dblp SYSTEM "$systemId">""",
      "\n<dblp>\n"
    ).mkString
    val body = Vector(
      Synth.article("x/1", Seq("A One"), "Uses &canary; entity.", "2020"),
      "\n",
      Synth.article("x/2", Seq("B Two"), "Plain.", "2020"),
      "\n",
      Synth.Epilog
    ).mkString
    val doc = (prolog + body).getBytes(UTF_8)
    val in = HtSupport.writeInput(s"$label.xml", doc, None)
    val out = HtSupport.newTempDir(s"ht-out-$label-")
    val s = settings(doc.length)
    val r = HtSupport.runXml(in, s"dblp-synthetic-$label", UTF_8, s, HtSupport.RunA, out)
    (r, out)

  bounded("DOCTYPE SYSTEM naming a local canary DTD: recorded, never read; entity rejected"):
    val marker = "CANARY-P4-" + "DTD-91ab"
    val dir = HtSupport.newTempDir("ht-canary-dtd-")
    val dtd = dir.resolve("canary.dtd")
    Files.writeString(dtd, s"""<!ENTITY canary "$marker">\n""", UTF_8)
    val uri = dtd.toUri.toString
    val (r, out) = systemIdRun(uri, "c")
    assertEquals(r.prolog.flatMap(_.doctypeSystemId), Some(uri))
    assertEquals(works(r).keySet, Set("dblp:x/2"))
    val codes = rejects(r).map(_.findings.map(_.code.toString))
    assertEquals(codes, Vector(Vector("UNPARSEABLE_RECORD")))
    HtSupport.allFiles(out).foreach { f =>
      val text = new String(Files.readAllBytes(f), ISO_8859_1)
      assert(!text.contains(marker), s"canary marker found in $f")
    }

  bounded("DOCTYPE SYSTEM naming a loopback URL (closed port 9): no fetch, bounded time"):
    val t0 = System.nanoTime()
    val (r, _) = systemIdRun("http://127.0.0.1:9/dblp.dtd", "n")
    assert((System.nanoTime() - t0) / 1e9 < 240.0, "run took too long")
    assertEquals(r.prolog.flatMap(_.doctypeSystemId), Some("http://127.0.0.1:9/dblp.dtd"))
    assertEquals(works(r).keySet, Set("dblp:x/2"))
    assertEquals(r.job(J01).count(CounterName.REJECTED), 1L)
