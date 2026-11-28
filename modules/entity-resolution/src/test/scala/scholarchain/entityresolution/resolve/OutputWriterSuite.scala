package scholarchain.entityresolution.resolve

import java.io.{FilterOutputStream, IOException, OutputStream}
import java.nio.charset.StandardCharsets.UTF_8
import java.nio.file.{Files, Path, Paths}
import java.nio.file.attribute.PosixFilePermission
import java.security.MessageDigest
import java.util.HexFormat

import scala.jdk.CollectionConverters.*

import scholarchain.core.blocking.CandidateEntityKind
import scholarchain.core.json.{ScholarJson, Wire}
import scholarchain.entityresolution.review.ReviewFixtures
import scholarchain.entityresolution.review.ReviewFixtures.right

/** HA21: the streaming ER output writer. The production run (file sink) against the in-memory seam,
  * checksums and counts of the written bytes, create-only and read-only files, and the failure
  * semantics (encoder failure, IO failure, interrupt: no run manifest or report, nothing deleted).
  * Synthetic fixtures only.
  */
class OutputWriterSuite extends munit.FunSuite:
  override def munitTimeout: scala.concurrent.duration.Duration =
    scala.concurrent.duration.Duration(10, "min")

  private val sha = "0123456789abcdef0123456789abcdef01234567"
  private val runR = "run-a1a1a1a1-a1a1-4a1a-8a1a-a1a1a1a1a1a1"
  private val runW = "run-b2b2b2b2-b2b2-4b2b-8b2b-b2b2b2b2b2b2"
  private val at = "2026-11-16T12:00:00Z"

  private def policyFile(name: String): Path =
    Vector(Paths.get("modules/entity-resolution/policy", name), Paths.get("policy", name))
      .find(Files.isRegularFile(_))
      .getOrElse(fail(s"policy file $name not found"))
  private lazy val confR = policyFile("er-resolution-v1.p0r12.researcher.conf")
  private lazy val confW = policyFile("er-resolution-v1.p0r12.work.conf")

  private lazy val runDirs: Vector[Path] =
    ReviewFixtures.writeRuns(Files.createTempDirectory("er-ow-runs"))

  private def args(kind: String, out: Path): Vector[String] =
    val (conf, run) = if kind == "RESEARCHER" then (confR, runR) else (confW, runW)
    Vector(
      "--kind",
      kind,
      "--config",
      conf.toString,
      "--out",
      out.toString,
      "--code-revision",
      sha,
      "--run-id",
      run,
      "--created-at",
      at,
      "--tree-state",
      "clean"
    ) ++ runDirs.map(_.toString)

  private def tmp(name: String): Path = Files.createTempDirectory("er-ow").resolve(name)

  private val common = Vector(
    "match-decision",
    "accepted",
    "rejected",
    "unresolved",
    "conflict",
    "cluster-violation",
    "llm-adjudication",
    "operational-review-queue"
  )
  private def expectedNames(kind: String): Vector[String] =
    val ds = common ++ (if kind == "RESEARCHER" then
                          Vector(
                            "canonical-researcher",
                            "identity-link",
                            "researcher-cluster-member",
                            "issued-researcher-id"
                          )
                        else Vector("work-cluster"))
    RunOutputs.ManifestFile +: ds.map(RunOutputs.part) :+ RunOutputs.ReportFile

  private def tree(dir: Path): Vector[String] =
    val s = Files.walk(dir)
    try
      s.iterator()
        .asScala
        .filter(Files.isRegularFile(_))
        .map(p => dir.relativize(p).toString)
        .toVector
        .sorted
    finally s.close()

  private def hex(md: MessageDigest): String = HexFormat.of().formatHex(md.digest())

  /** SHA-256 and "\n" count of a file, read independently of the writer in 1 MiB chunks. */
  private def independent(p: Path): (String, Long, Long) =
    val md = MessageDigest.getInstance("SHA-256")
    val in = Files.newInputStream(p)
    var newlines = 0L
    var size = 0L
    try
      val buf = new Array[Byte](1 << 20)
      var n = in.read(buf)
      while n >= 0 do
        md.update(buf, 0, n)
        var i = 0
        while i < n do
          if buf(i) == '\n'.toByte then newlines += 1
          i += 1
        size += n
        n = in.read(buf)
    finally in.close()
    (hex(md), newlines, size)

  private def readOnly(p: Path): Boolean =
    if !Files.getFileStore(p).supportsFileAttributeView("posix") then !p.toFile.canWrite
    else
      val perms = Files.getPosixFilePermissions(p).asScala
      !perms.exists(x =>
        x == PosixFilePermission.OWNER_WRITE || x == PosixFilePermission.GROUP_WRITE ||
          x == PosixFilePermission.OTHERS_WRITE
      )

  private lazy val runningCode: CodeIdentity = right(CodeIdentity.current(sha, "clean"))

  private def prepared(kind: String): OutputPlan =
    val a = right(RunResolution.parseArgs(args(kind, tmp("unused"))))
    right(RunResolution.prepare(a, Adjudicator.Unavailable, Vector.empty))

  /** A sink that injects IO failures around a real [[FileSink]]. `raceReport` creates a foreign
    * run-report.json just before the report is published.
    */
  private final class FaultySink(
      inner: FileSink,
      failCreate: Option[String] = None,
      failWrite: Option[String] = None,
      raceReport: Option[Path] = None
  ) extends OutputSink:
    def publish(from: String, to: String): Unit =
      raceReport.foreach(dir => Files.write(dir.resolve(to), "foreign".getBytes(UTF_8)))
      inner.publish(from, to)
    def incompleteFinding: String = inner.incompleteFinding
    def prepare(names: Vector[String]): Either[String, Unit] = inner.prepare(names)
    def create(name: String): OutputStream =
      if failCreate.contains(name) then throw IOException(s"injected create failure: $name")
      val os = inner.create(name)
      if !failWrite.contains(name) then os
      else
        new FilterOutputStream(os):
          override def write(b: Int): Unit = throw IOException(s"injected write failure: $name")
          override def write(b: Array[Byte], off: Int, len: Int): Unit =
            throw IOException(s"injected write failure: $name")
    def seal(name: String): Unit = inner.seal(name)

  // ------------------------------------------------------------------ equivalence

  Vector("RESEARCHER", "WORK").foreach { kind =>
    test(s"$kind: the file writer and the in-memory seam write identical bytes, names, order") {
      val out = tmp(kind.toLowerCase)
      val (report, paths) = right(RunResolution.run(args(kind, out)))
      val a = right(RunResolution.parseArgs(args(kind, tmp("mem"))))
      val mem = right(RunResolution.resolve(a, Adjudicator.Unavailable, Vector.empty))
      assertEquals(mem.files.map(_._1), expectedNames(kind))
      assertEquals(paths, expectedNames(kind).map(out.resolve))
      assertEquals(tree(out), expectedNames(kind).sorted)
      mem.files.foreach { (n, b) =>
        assert(java.util.Arrays.equals(Files.readAllBytes(out.resolve(n)), b), s"$kind $n differs")
      }
      assertEquals(report, mem.report)
      assert(mem.files.exists((n, b) => n == RunOutputs.part("match-decision") && b.nonEmpty))
    }

    test(s"$kind: report outputs equal an independent hash and count; files are read-only") {
      val out = tmp(kind.toLowerCase)
      val (report, _) = right(RunResolution.run(args(kind, out)))
      assertEquals(report.outputs.map(_.name), expectedNames(kind).init)
      report.outputs.foreach { o =>
        val (h, lines, _) = independent(out.resolve(o.name))
        assertEquals(o.sha256, h, o.name)
        assertEquals(o.records.toLong, lines, o.name)
      }
      assertEquals(report.outputs.head.records, 1)
      val reportBytes = Files.readAllBytes(out.resolve(RunOutputs.ReportFile))
      assertEquals(
        new String(reportBytes, UTF_8),
        ScholarJson.write(report, indent = 2) + "\n"
      )
      expectedNames(kind).foreach(n => assert(readOnly(out.resolve(n)), s"$n is writable"))
    }
  }

  // ------------------------------------------------------------------ create-only

  test("a non-empty output directory is refused before anything is written") {
    val out = Files.createTempDirectory("er-ow-nonempty")
    val foreign = out.resolve("foreign.txt")
    Files.write(foreign, "keep".getBytes(UTF_8))
    val r = RunResolution.run(args("WORK", out))
    assert(r.left.exists(_.exists(_.contains("is not empty"))), r.toString)
    assertEquals(tree(out), Vector("foreign.txt"))
    assertEquals(new String(Files.readAllBytes(foreign), UTF_8), "keep")
    // the same refusal through the writer itself
    val w = RunOutputs.writeTo(out, prepared("WORK"))
    assert(w.left.exists(_.exists(_.contains("is not empty"))), w.toString)
    assertEquals(tree(out), Vector("foreign.txt"))
    // an existing regular file is refused as well
    val file = Files.createTempFile("er-ow-file", ".txt")
    val f = RunOutputs.writeTo(file, prepared("WORK"))
    assert(f.left.exists(_.exists(_.contains("is not a directory"))), f.toString)
    assertEquals(Files.size(file), 0L)
  }

  // ------------------------------------------------------------------ failures

  private final case class Fixture(
      lp: LoadedPolicy,
      v: VerifiedInputs,
      c: RunContext,
      ds: Vector[Decided],
      cr: ClusterResult
  )

  private def fixture(kind: CandidateEntityKind): Fixture =
    val conf = if kind == CandidateEntityKind.RESEARCHER then confR else confW
    val lp = right(LoadedPolicy.load(kind, conf))
    val v = ErFixtures.verified(ErFixtures.base)
    val c = ErFixtures.ctx(kind, Some(lp.policy))
    val ds = Resolver.decide(v, c)
    val cr =
      if kind == CandidateEntityKind.RESEARCHER then Clustering.researchers(v, c, ds, Vector.empty)
      else Clustering.works(v, c, ds)
    Fixture(lp, v, c, ds, cr)

  private def encoderFindings[T](x: T)(using scholarchain.core.json.RecordCodec[T]) =
    Wire.encode(x) match
      case Left(fs) => fs.map(_.toString)
      case Right(_) => fail(s"the corrupted record encodes: $x")

  test("a decision encoder failure refuses the run before anything is written") {
    val f = fixture(CandidateEntityKind.WORK)
    assert(f.ds.size >= 2, s"fixture has ${f.ds.size} decisions")
    val bad = f.ds(1).copy(decision = f.ds(1).decision.copy(confidence = 2.0))
    val decided = f.ds.updated(1, bad)
    val out = tmp("enc-decision")
    val p = RunOutputs.plan(f.v, f.c, f.lp, sha, decided, f.cr, Some(runningCode))
    // the pre-HA21 findings: those of the complete decision table (the first failing dataset)
    assertEquals(p.left.toOption, Some(encoderFindings(bad.decision)))
    val r = p.flatMap(RunOutputs.writeTo(out, _))
    assert(r.left.exists(!_.exists(_.contains("INCOMPLETE"))), r.toString)
    assert(!Files.exists(out), "a refused run created its output directory")
    assert(RunOutputs.assemble(f.v, f.c, f.lp, sha, decided, f.cr, Some(runningCode)).isLeft)
  }

  test("a canonical-researcher or identity-link encoder failure refuses the run, nothing written") {
    val f = fixture(CandidateEntityKind.RESEARCHER)
    assert(f.cr.canonical.nonEmpty, "fixture has no canonical researcher")
    val badC = f.cr.canonical(0).copy(identityConfidence = 2.0)
    val crC = f.cr.copy(canonical = f.cr.canonical.updated(0, badC))
    val outC = tmp("enc-canonical")
    val rc = RunOutputs
      .plan(f.v, f.c, f.lp, sha, f.ds, crC, Some(runningCode))
      .flatMap(RunOutputs.writeTo(outC, _))
    assertEquals(rc.left.toOption, Some(encoderFindings(badC)))
    assert(!Files.exists(outC), "a refused run created its output directory")
    if f.cr.links.nonEmpty then
      val l = f.cr.links(0)
      // another policy version makes the stored linkId differ from its formula (a REJECT)
      val badL = l.copy(policyVersion = l.policyVersion + "x")
      val crL = f.cr.copy(links = f.cr.links.updated(0, badL))
      val outL = tmp("enc-link")
      val rl = RunOutputs
        .plan(f.v, f.c, f.lp, sha, f.ds, crL, Some(runningCode))
        .flatMap(RunOutputs.writeTo(outL, _))
      assertEquals(rl.left.toOption, Some(encoderFindings(badL)))
      assert(!Files.exists(outL), "a refused run created its output directory")
    // pre-HA21 order: a failing decision table wins over a failing canonical dataset
    val badD = f.ds(0).copy(decision = f.ds(0).decision.copy(confidence = 2.0))
    val both = RunOutputs.plan(f.v, f.c, f.lp, sha, f.ds.updated(0, badD), crC, Some(runningCode))
    assertEquals(both.left.toOption, Some(encoderFindings(badD.decision)))
  }

  test("writer defence: an encoder Left mid-dataset of a hand-built plan stops, INCOMPLETE") {
    val p = prepared("WORK")
    val d = p.datasets.head
    val failing = d.copy(records =
      () =>
        d.records().take(1) ++ Iterator(Left(Vector("injected encoder finding"))) ++
          d.records().drop(1)
    )
    val parent = Files.createTempDirectory("er-ow-enc")
    val sibling = parent.resolve("sibling.txt")
    Files.write(sibling, "untouched".getBytes(UTF_8))
    val out = parent.resolve("out")
    val r = RunOutputs.writeTo(out, p.copy(datasets = failing +: p.datasets.tail))
    val findings = r.left.getOrElse(fail("an encoder failure was accepted"))
    assertEquals(findings.init, Vector("injected encoder finding"))
    assert(findings.last.contains("INCOMPLETE") && findings.last.contains(out.toString), findings)
    assertEquals(tree(out), Vector(RunOutputs.part("match-decision")))
    val first = d.records().next().getOrElse(fail("record 0 does not encode")) + "\n"
    val written = Files.readAllBytes(out.resolve(RunOutputs.part("match-decision")))
    assertEquals(new String(written, UTF_8), first)
    assert(!Files.exists(out.resolve(RunOutputs.ManifestFile)))
    assert(!Files.exists(out.resolve(RunOutputs.ReportFile)))
    assertEquals(tree(parent), Vector("out/" + RunOutputs.part("match-decision"), "sibling.txt"))
    assertEquals(new String(Files.readAllBytes(sibling), UTF_8), "untouched")
  }

  test("an interrupt before writing refuses the run without creating the output directory") {
    val p = prepared("WORK")
    val out = tmp("interrupt-before")
    try
      Thread.currentThread().interrupt()
      val r = RunOutputs.writeTo(out, p)
      assert(Thread.currentThread().isInterrupted, "the writer cleared the interrupt flag")
      assertEquals(r.left.toOption, Some(Vector("the run was interrupted; no output was written")))
      assert(!Files.exists(out), "an interrupted run created its output directory")
    finally Thread.interrupted()
  }

  test("a report close failure leaves no run-report.json, only the temporary report") {
    val out = tmp("report-close")
    val sink = FaultySink(FileSink(out), failWrite = Some(RunOutputs.ReportTemp))
    val r = RunOutputs.write(prepared("WORK"), sink)
    val findings = r.left.getOrElse(fail("a report failure was accepted"))
    assert(findings.exists(_.contains("injected write failure")), findings)
    assert(findings.last.contains("INCOMPLETE"), findings)
    assert(!Files.exists(out.resolve(RunOutputs.ReportFile)), "a run-report.json was published")
    assert(Files.exists(out.resolve(RunOutputs.ReportTemp)), "the temporary report was removed")
    assert(Files.exists(out.resolve(RunOutputs.ManifestFile)))
  }

  test("publishing the report never replaces an existing run-report.json") {
    val out = tmp("report-race")
    val sink = FaultySink(FileSink(out), raceReport = Some(out))
    val r = RunOutputs.write(prepared("WORK"), sink)
    val findings = r.left.getOrElse(fail("a report publish race was accepted"))
    assert(findings.exists(_.contains("cannot be published")), findings)
    assert(findings.last.contains("INCOMPLETE"), findings)
    val report = Files.readAllBytes(out.resolve(RunOutputs.ReportFile))
    assertEquals(new String(report, UTF_8), "foreign")
    assert(readOnly(out.resolve(RunOutputs.ReportTemp)), "the temporary report is not sealed")
  }

  Vector(CandidateEntityKind.RESEARCHER, CandidateEntityKind.WORK).foreach { kind =>
    test(s"$kind: every dataset equals the pre-HA21 formula xs.map(encode + newline).mkString") {
      val f = fixture(kind)
      def codec[T](xs: Vector[T])(using scholarchain.core.json.RecordCodec[T]) =
        (xs.map(x => right(Wire.encode(x)) + "\n").mkString.getBytes(UTF_8), xs.size)
      def json[T](xs: Vector[T])(using ScholarJson.ReadWriter[T]) =
        (xs.map(x => ScholarJson.write(x) + "\n").mkString.getBytes(UTF_8), xs.size)
      val ds = f.ds.map(_.decision)
      def by(o: scholarchain.core.enums.MatchOutcome) = codec(ds.filter(_.decision == o))
      val llm = f.c.cache.records
      val p = right(RunOutputs.plan(f.v, f.c, f.lp, sha, f.ds, f.cr, Some(runningCode)))
      val items = RunOutputs.reviewItems(f.v, f.ds, f.cr)
      val out = tmp(s"formula-$kind")
      val (report, _) = right(RunOutputs.writeTo(out, p))
      val expected = Vector(
        "match-decision" -> codec(ds),
        "accepted" -> by(scholarchain.core.enums.MatchOutcome.ACCEPTED),
        "rejected" -> by(scholarchain.core.enums.MatchOutcome.REJECTED),
        "unresolved" -> by(scholarchain.core.enums.MatchOutcome.UNRESOLVED),
        "conflict" -> by(scholarchain.core.enums.MatchOutcome.CONFLICT),
        "cluster-violation" -> json(f.cr.violations),
        "llm-adjudication" -> json(llm),
        "operational-review-queue" -> json(items)
      ) ++ (if kind == CandidateEntityKind.RESEARCHER then
              Vector(
                "canonical-researcher" -> codec(f.cr.canonical),
                "identity-link" -> codec(f.cr.links),
                "researcher-cluster-member" -> json(f.cr.members),
                "issued-researcher-id" -> json(f.cr.issued)
              )
            else Vector("work-cluster" -> json(f.cr.workClusters)))
      assertEquals(report.outputs.tail.map(_.name), expected.map((n, _) => RunOutputs.part(n)))
      expected.zip(report.outputs.tail).foreach { case ((n, (bytes, count)), o) =>
        val onDisk = Files.readAllBytes(out.resolve(RunOutputs.part(n)))
        assert(java.util.Arrays.equals(onDisk, bytes), s"$kind $n differs from the formula")
        assertEquals(o.records, count, n)
      }
      assert(ds.nonEmpty, s"$kind fixture has no decisions")
    }
  }

  test("an IO failure at create of a later dataset leaves no manifest or report") {
    val out = tmp("io-create")
    val later = RunOutputs.part("operational-review-queue")
    val sink = FaultySink(FileSink(out), failCreate = Some(later))
    val r = RunOutputs.write(prepared("RESEARCHER"), sink)
    val findings = r.left.getOrElse(fail("an IO failure was accepted"))
    assert(findings.exists(_.contains("injected create failure")), findings)
    assert(findings.last.contains("INCOMPLETE"), findings)
    val before = expectedNames("RESEARCHER").slice(1, 8)
    assertEquals(tree(out), before.sorted)
    before.foreach(n => assert(readOnly(out.resolve(n)), s"$n complete but writable"))
    assert(!Files.exists(out.resolve(RunOutputs.ManifestFile)))
    assert(!Files.exists(out.resolve(RunOutputs.ReportFile)))
  }

  test("an IO failure while writing a dataset leaves no manifest or report, deletes nothing") {
    val out = tmp("io-write")
    val target = RunOutputs.part("match-decision")
    val p = prepared("WORK")
    assert(p.datasets.head.records().hasNext, "no decision to write")
    val r = RunOutputs.write(p, FaultySink(FileSink(out), failWrite = Some(target)))
    val findings = r.left.getOrElse(fail("an IO failure was accepted"))
    assert(findings.exists(_.contains("injected write failure")), findings)
    assert(findings.last.contains("INCOMPLETE"), findings)
    assertEquals(tree(out), Vector(target))
    assert(!Files.exists(out.resolve(RunOutputs.ManifestFile)))
    assert(!Files.exists(out.resolve(RunOutputs.ReportFile)))
  }

  test("an interrupt between records leaves no manifest or report and keeps the flag") {
    val out = tmp("interrupt")
    val p = prepared("RESEARCHER")
    val name = "match-decision"
    val d = p.datasets.find(_.name == name).get
    assert(d.records().size >= 2, "fixture has fewer than two decisions")
    def interruptAfterFirst(): Iterator[Either[Vector[String], String]] =
      var n = 0
      d.records().map { r =>
        n += 1
        if n == 1 then Thread.currentThread().interrupt()
        r
      }
    val interrupting = d.copy(records = () => interruptAfterFirst())
    val p2 = p.copy(datasets = p.datasets.map(x => if x.name == name then interrupting else x))
    try
      val r = RunOutputs.writeTo(out, p2)
      assert(Thread.currentThread().isInterrupted, "the writer cleared the interrupt flag")
      val findings = r.left.getOrElse(fail("an interrupted write was accepted"))
      assert(findings.exists(_.contains("interrupted")), findings)
      assert(findings.last.contains("INCOMPLETE"), findings)
      assert(Files.exists(out.resolve(RunOutputs.part(name))), "the partial file was removed")
      assert(!Files.exists(out.resolve(RunOutputs.ManifestFile)))
      assert(!Files.exists(out.resolve(RunOutputs.ReportFile)))
      assertEquals(tree(out), Vector(RunOutputs.part(name)))
    finally Thread.interrupted()
  }

  // ------------------------------------------------------------------ bounded buffering

  test("a ~400 MB generated dataset streams through the file writer with bounded heap growth") {
    val records = 2000000
    // 24 bytes of JSON around the pad: {"i": (5) + 9 digits + ,"pad":" (8) + "} (2)
    val pad = "x" * 176
    def line(i: Int): String = s"""{"i":${"%09d".format(i)},"pad":"$pad"}"""
    assertEquals(line(0).getBytes(UTF_8).length, 200)
    val rt = Runtime.getRuntime
    def used(): Long =
      System.gc()
      rt.totalMemory - rt.freeMemory
    val baseline = used()
    var peak = baseline
    val gen = Iterator.range(0, records).map { i =>
      if i % 100000 == 0 then peak = math.max(peak, used())
      Right(line(i))
    }
    val dir = tmp("large")
    val name = "large/part-00000.jsonl"
    val sink = FileSink(dir)
    right(sink.prepare(Vector(name)))
    val p = dir.resolve(name)
    try
      val o = right(OutputWriter.writeFile(sink, name, gen, OutputWriter.threadInterrupted))
      peak = math.max(peak, used())
      val expected = MessageDigest.getInstance("SHA-256")
      (0 until records).foreach(i => expected.update((line(i) + "\n").getBytes(UTF_8)))
      val (h, lines, size) = independent(p)
      assertEquals(o.records, records)
      assertEquals(lines, records.toLong)
      assertEquals(size, records.toLong * 201)
      assertEquals(o.sha256, h)
      assertEquals(h, hex(expected))
      assert(readOnly(p), "the completed file is writable")
      val growth = peak - baseline
      assert(growth < 64L * 1024 * 1024, s"heap grew by $growth bytes while writing $size bytes")
    finally
      // the test's own temporary file and directories (innermost first)
      Vector(p, p.getParent, dir, dir.getParent).foreach(x => Files.deleteIfExists(x))
  }
