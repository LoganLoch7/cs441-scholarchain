package scholarchain.entityresolutiontests

import java.io.{FilterOutputStream, IOException, OutputStream}
import java.nio.ByteBuffer
import java.nio.charset.CodingErrorAction
import java.nio.charset.StandardCharsets.UTF_8
import java.nio.file.{Files, LinkOption, Path, Paths, StandardOpenOption}
import java.nio.file.attribute.PosixFilePermission
import java.security.MessageDigest
import java.util.{Arrays, HexFormat}

import scala.collection.mutable
import scala.jdk.CollectionConverters.*

import scholarchain.core.blocking.CandidateEntityKind
import scholarchain.core.enums.MatchOutcome
import scholarchain.core.json.{ScholarJson, Wire}
import scholarchain.core.model.MatchDecision
import scholarchain.entityresolution.resolve.{Adjudicator, FileSink, MemorySink, OutputDataset}
import scholarchain.entityresolution.resolve.{OutputPlan, OutputSink, RunOutput, RunOutputs}
import scholarchain.entityresolution.resolve.{RunReport, RunResolution}
import scholarchain.entityresolution.resolve.{Clustering, CodeIdentity, LoadedPolicy, Resolver}
import scholarchain.entityresolutiontests.ErKit.*

// HA21, independent adversarial verification of the streaming ER output writer (c11). Angles not
// covered by the owner's OutputWriterSuite (which uses the module's ReviewFixtures):
//   - an independent ErKit fixture whose RESEARCHER and WORK runs each decide ACCEPTED, REJECTED,
//     UNRESOLVED and CONFLICT pairs, with non-ASCII names and titles (Latin diacritics, combining
//     marks, CJK, astral-plane emoji and ideographs); the production run on disk equals the
//     in-memory seam byte for byte, and the four outcome tables are re-derived independently from
//     the complete table read back from disk;
//   - every report output re-hashed and re-counted from disk; the file set is exactly the report
//     outputs plus run-report.json; strict UTF-8; newline-terminated lines; read-only files;
//     zero-byte empty datasets with the SHA-256 of empty input; U+2028 / U+0085 inside a record;
//   - failure semantics in LATER datasets (Left findings in the last dataset, an encoder exception
//     in a middle one), close and flush IO failures of the last dataset, an interrupt raised after
//     the last dataset and before the run manifest (flag function and real thread flag); in every
//     case no manifest, no report, an INCOMPLETE finding naming the directory, earlier files
//     complete and sealed, the failed file left unsealed, and every sibling path unchanged;
//   - refusal of a non-empty directory, a regular file and a directory holding only a hidden file,
//     through the CLI path and the writer, with every existing byte unchanged;
//   - bounded buffering of RunOutputs.write + FileSink on a lazily generated >= 300 MB dataset, with
//     a MemorySink negative control proving the heap measurement detects whole-dataset buffering;
//   - an opt-in exporter of the fixture input run directories (-Dscholarchain.er.c11.fixtureOut).
// Synthetic records only; every file lives in a temporary directory, except the opt-in export.
class StreamingOutputAdversarialSuite extends munit.FunSuite:
  override def munitTimeout: scala.concurrent.duration.Duration =
    scala.concurrent.duration.Duration(20, "min")

  private type Rec = Either[Vector[String], String]

  private val runCreatedAt = "2026-11-16T09:30:00Z"
  private val runIds: Map[String, String] = Map(
    "RESEARCHER" -> "run-c1100000-0000-4000-8000-000000000001",
    "WORK" -> "run-c1100000-0000-4000-8000-000000000002"
  )
  private val kinds = Vector("RESEARCHER", "WORK")
  private val EmptySha = "e3b0c44298fc1c149afbf4c8996fb92427ae41e4649b934ca495991b7852b855"
  private val MiB = 1024L * 1024L
  private val FixtureOutProperty = "scholarchain.er.c11.fixtureOut"

  // ------------------------------------------------------------------ fixture

  private val k1 = "conf/et/C11Uni1"
  private val k2 = "conf/et/C11Con2"
  private val k3 = "conf/et/C11Rej3"
  private val k4 = "conf/et/C11Unr4"
  private val k5 = "conf/et/C11Acc5"
  private val o1 = "W9811000001"
  private val o2 = "W9811000002"
  private val o3 = "W9811000003"
  private val o4 = "W9811000004"
  private val o5 = "W9811000005"

  private val doiU1 = "10.5555/c11-u1"
  private val doiD5 = "10.5555/c11-d5"
  // CJK and an astral-plane emoji (U+1F980) after three Latin significant tokens
  private val titleU1 = "Graph Sketches for Unicode Streams 東京 🦀"
  // an astral-plane CJK Extension B ideograph (U+2000B)
  private val titleC2 = "Conflicting Identifiers in Résumé Graphs 𠀋"
  private val titleD5 = "Ørsted Currents in Ærø Microgrids 𠀋"
  // combining diaeresis (NFD), not the precomposed letter
  private val zoe = "Zoë Brontë" -> noIds
  private val mateus = "Mateus Conceição" -> noIds

  private val c11Data = Data(
    Vector(
      dblpWork(
        k1,
        titleU1,
        Some(doiU1),
        Vector(
          "José Álvarez" -> Vector(orc -> orcidA, pid -> "https://dblp.org/pid/81/1"),
          "Ingrid Sørensen" -> noIds,
          "Tomás Ibáñez" -> noIds
        )
      ),
      dblpWork(k2, titleC2, Some("10.5555/c11-c2a"), Vector("Hélène Dubois" -> noIds)),
      dblpWork(
        k3,
        "Quantum Lattice Sieving under Noisy Café Benchmarks Revisited Again",
        None,
        Vector("Björn Lindqvist" -> noIds),
        Some(2023)
      ),
      dblpWork(
        k4,
        "Adaptive Bloom Filters for Ñandú Telemetry Pipelines 🦀",
        None,
        Vector(zoe, mateus, "Lars Ödegaard" -> noIds)
      ),
      dblpWork(k5, titleD5, Some(doiD5), Vector("Øyvind Ærø" -> Vector(orc -> orcidB)))
    ),
    sourceWorks = Vector(
      oaWork(
        o1,
        titleU1,
        Some(doiU1),
        Vector(
          "José Álvarez" -> Vector(orc -> orcidA),
          "Kazuo Tanaka" -> noIds,
          "Siobhán Ní Bhriain" -> noIds
        )
      ),
      oaWork(o2, titleC2, Some("10.5555/c11-c2b"), Vector("Hélène Dubois" -> noIds)),
      oaWork(
        o3,
        "Quantum Lattice Sieving for Distributed Ledger Consensus Protocols Today",
        None,
        Vector("Ama Mensah" -> noIds),
        Some(2022)
      ),
      oaWork(
        o4,
        "Adaptive Bloom Filters for Ñandú Telemetry Systems",
        None,
        Vector(zoe, mateus, "Priya Raghunathan" -> noIds)
      ),
      oaWork(o5, titleD5, Some(doiD5), Vector("Øyvind Ærø" -> Vector(orc -> orcidC)))
    ),
    persons = Vector(person(orcidA, "José", "Álvarez", Vector(doiU1))),
    candidatePairs = Vector(
      // WORK: DOI conflict, low score (REJECTED), mid score (UNRESOLVED)
      s"dblp:$k2" -> s"openalex:$o2",
      s"dblp:$k3" -> s"openalex:$o3",
      s"dblp:$k4" -> s"openalex:$o4",
      // RESEARCHER: incompatible names on one author slot (REJECTED), equal names without
      // independent evidence (UNRESOLVED), disjoint ORCID iDs (CONFLICT)
      mention(k1, 2) -> oaAuthor(o1, 2),
      mention(k4, 1) -> oaAuthor(o4, 1),
      mention(k5, 1) -> oaAuthor(o5, 1)
    )
  )
  // ACCEPTED: the shared DOI groups (works k1/o1, k5/o5) and the ORCID group of José Álvarez

  private def writeInputRuns(root: Path): Vector[Path] =
    val (s, b) = writeRuns(root, c11Data)
    Vector(s, b)

  private lazy val inputDirs: Vector[Path] =
    writeInputRuns(Files.createTempDirectory("et-c11-runs"))

  private def conf(kind: String): Path =
    policyFile(s"er-resolution-v1.p0r12.${kind.toLowerCase}.conf")

  private def argVec(kind: String, dirs: Vector[Path], out: Path): Vector[String] =
    Vector(
      "--kind",
      kind,
      "--config",
      conf(kind).toString,
      "--out",
      out.toString,
      "--code-revision",
      codeRevision,
      "--run-id",
      runIds(kind),
      "--created-at",
      runCreatedAt,
      "--tree-state",
      "clean"
    ) ++ dirs.map(_.toString)

  private def newOut(label: String): Path =
    Files.createTempDirectory(s"et-c11-$label").resolve("out")

  private def argsOf(kind: String): RunResolution.Args =
    right(RunResolution.parseArgs(argVec(kind, inputDirs, newOut("unused"))))

  private def planOf(kind: String): OutputPlan =
    RunResolution.prepare(argsOf(kind), Adjudicator.Unavailable, Vector.empty) match
      case Right(p) => p
      case Left(es) => fail(s"$kind: prepare refused: ${es.take(10).mkString("; ")}")

  private val memCache = mutable.Map.empty[String, RunOutput]

  private def resolved(kind: String): RunOutput =
    RunResolution.resolve(argsOf(kind), Adjudicator.Unavailable, Vector.empty) match
      case Right(o) => o
      case Left(es) => fail(s"$kind: resolve refused: ${es.take(10).mkString("; ")}")

  private def memory(kind: String): RunOutput = memCache.getOrElseUpdate(kind, resolved(kind))

  private def reference(kind: String): Map[String, Array[Byte]] = memory(kind).files.toMap

  private def runOnDisk(kind: String, out: Path): (RunReport, Vector[Path]) =
    RunResolution.run(argVec(kind, inputDirs, out)) match
      case Right(r) => r
      case Left(es) => fail(s"$kind: run refused: ${es.take(10).mkString("; ")}")

  // ------------------------------------------------------------------ independent inspection

  private def hex(b: Array[Byte]): String = HexFormat.of().formatHex(b)

  private def strictUtf8(b: Array[Byte]): String =
    UTF_8
      .newDecoder()
      .onMalformedInput(CodingErrorAction.REPORT)
      .onUnmappableCharacter(CodingErrorAction.REPORT)
      .decode(ByteBuffer.wrap(b))
      .toString

  /** The records of a JSON Lines file: strict UTF-8, every line terminated by "\n". */
  private def recordLines(p: Path): Vector[String] =
    val s = strictUtf8(Files.readAllBytes(p))
    if s.isEmpty then Vector.empty
    else
      assert(s.endsWith("\n"), s"$p does not end with a newline")
      s.split("\n", -1).toVector.init

  /** SHA-256, "\n" count and size of a file, streamed in 1 MiB chunks (not the writer's code). */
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
    (hex(md.digest()), newlines, size)

  private def readOnly(p: Path): Boolean =
    if !Files.getFileStore(p).supportsFileAttributeView("posix") then !p.toFile.canWrite
    else
      val w = Set(
        PosixFilePermission.OWNER_WRITE,
        PosixFilePermission.GROUP_WRITE,
        PosixFilePermission.OTHERS_WRITE
      )
      !Files.getPosixFilePermissions(p).asScala.exists(w)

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

  /** Every path below `dir` (directories too) with the bytes of regular files. */
  private def snapshot(dir: Path): Snapshot =
    val s = Files.walk(dir)
    try
      s.iterator()
        .asScala
        .toVector
        .map(p =>
          dir.relativize(p).toString ->
            Option.when(Files.isRegularFile(p))(Files.readAllBytes(p).toVector)
        )
        .sortBy(_._1)
    finally s.close()

  /** Deletes `dir` and everything below it (only directories this suite created). */
  private def deleteTree(dir: Path): Unit =
    if Files.exists(dir) then
      val s = Files.walk(dir)
      val all =
        try s.iterator().asScala.toVector
        finally s.close()
      all.sortBy(-_.getNameCount).foreach(Files.deleteIfExists(_))

  private val outcomeTables: Vector[(String, MatchOutcome)] = Vector(
    "accepted" -> MatchOutcome.ACCEPTED,
    "rejected" -> MatchOutcome.REJECTED,
    "unresolved" -> MatchOutcome.UNRESOLVED,
    "conflict" -> MatchOutcome.CONFLICT
  )

  private def decodeDecision(kind: String, line: String): MatchDecision =
    Wire.decode[MatchDecision](line) match
      case Right(d) => d
      case Left(fs) => fail(s"$kind: undecodable decision line: $fs")

  private def mustBeNonEmpty(kind: String): Vector[String] =
    Vector(
      "match-decision",
      "accepted",
      "rejected",
      "unresolved",
      "conflict",
      "operational-review-queue"
    ) ++ (if kind == "RESEARCHER" then
            Vector("canonical-researcher", "researcher-cluster-member", "issued-researcher-id")
          else Vector("work-cluster"))

  // ------------------------------------------------------------------ 1. outcomes, disk == memory

  kinds.foreach { kind =>
    test(s"$kind: run on disk == resolve in memory byte for byte; outcome tables re-derived") {
      val out = newOut(s"eq-${kind.toLowerCase}")
      val (report, paths) = runOnDisk(kind, out)
      val mem = memory(kind)
      assertEquals(paths, mem.files.map((n, _) => out.resolve(n)), s"$kind: written paths")
      assertEquals(tree(out), mem.files.map(_._1).sorted, s"$kind: file set")
      mem.files.foreach { (n, b) =>
        val disk = Files.readAllBytes(out.resolve(n))
        val sizes = s"${disk.length} vs ${b.length} bytes"
        assert(Arrays.equals(disk, b), s"$kind: $n differs ($sizes)")
      }
      assertEquals(report, mem.report, s"$kind: report")
      // the complete table, read back from disk and decoded independently
      val complete = recordLines(out.resolve(RunOutputs.part("match-decision")))
      val decoded: Vector[MatchDecision] = complete.map(decodeDecision(kind, _))
      complete.zip(decoded).foreach { (l, d) =>
        assertEquals(right(Wire.encode(d)), l, s"$kind: decision line does not round-trip")
      }
      val byOutcome = decoded.groupMapReduce(_.decision)(_ => 1)(_ + _)
      outcomeTables.foreach { (_, o) =>
        assert(byOutcome.contains(o), s"$kind: precondition: no $o decision (counts $byOutcome)")
      }
      val tableSizes = outcomeTables.map { (ds, o) =>
        val got = recordLines(out.resolve(RunOutputs.part(ds)))
        val want = complete.zip(decoded).collect { case (l, d) if d.decision == o => l }
        assertEquals(got, want, s"$kind: $ds is not the complete table filtered by $o in order")
        got.size
      }
      assertEquals(complete.size, tableSizes.sum, s"$kind: complete != sum of the outcome tables")
      // every dataset the fixture can fill is non-empty
      mustBeNonEmpty(kind).foreach { ds =>
        assert(
          Files.size(out.resolve(RunOutputs.part(ds))) > 0,
          s"$kind: precondition: $ds is empty"
        )
      }
      // non-ASCII text reached the written bytes
      assert(
        mem.files.exists((_, b) => b.exists(_ < 0)),
        s"$kind: no non-ASCII byte in any output file"
      )
    }
  }

  // ------------------------------------------------------------------ 2. independent verification

  kinds.foreach { kind =>
    test(s"$kind: report outputs re-hashed and re-counted from disk; strict UTF-8; read-only") {
      val out = newOut(s"verify-${kind.toLowerCase}")
      val (report, _) = runOnDisk(kind, out)
      val expected = report.outputs.map(_.name) :+ RunOutputs.ReportFile
      assertEquals(expected.distinct.size, expected.size, s"$kind: duplicate output names")
      assertEquals(tree(out), expected.sorted, s"$kind: files on disk != report outputs + report")
      assertEquals(report.outputs.head.name, RunOutputs.ManifestFile)
      assertEquals(report.outputs.head.records, 1)
      assert(!Files.exists(out.resolve(RunOutputs.ReportTemp)), s"$kind: report temp file left")
      report.outputs.foreach { o =>
        val p = out.resolve(o.name)
        val bytes = Files.readAllBytes(p)
        val sha = hex(MessageDigest.getInstance("SHA-256").digest(bytes))
        assertEquals(o.sha256, sha, s"$kind: ${o.name} sha256")
        assertEquals(independent(p), (sha, o.records.toLong, bytes.length.toLong), o.name)
        val ls = recordLines(p)
        assertEquals(ls.size, o.records, s"$kind: ${o.name} records")
        ls.foreach { l =>
          assert(!l.contains('\r'), s"$kind: ${o.name}: carriage return in a record")
          assert(ujson.read(l).objOpt.isDefined, s"$kind: ${o.name}: a record is not an object")
        }
        if o.records == 0 then
          assertEquals(bytes.length, 0, s"$kind: empty ${o.name} is not zero bytes")
          assertEquals(o.sha256, EmptySha, s"$kind: empty ${o.name} sha256")
        else assert(bytes.nonEmpty)
        assert(readOnly(p), s"$kind: ${o.name} is writable")
      }
      val rp = out.resolve(RunOutputs.ReportFile)
      val text = strictUtf8(Files.readAllBytes(rp))
      assert(text.endsWith("\n"), s"$kind: run report does not end with a newline")
      assertEquals(ScholarJson.read[RunReport](text), report, s"$kind: report read back")
      assert(readOnly(rp), s"$kind: run report is writable")
    }
  }

  test("hand-built plan: empty datasets are zero bytes; astral, combining and U+2028 kept") {
    val unicode: Vector[String] = Vector(
      "{\"t\":\"Zoë Brontë\"}",
      "{\"t\":\"🦀 crab 𝔊raph 𠀋\"}",
      "{\"t\":\"東京 café Ñandú\"}",
      "{\"t\":\"a b\u0085c 👩‍💻\"}"
    )
    val p0 = planOf("WORK")
    val p = p0.copy(datasets =
      Vector(
        OutputDataset("et-empty-a", () => Iterator.empty),
        OutputDataset("et-unicode", () => unicode.iterator.map(l => Right(l))),
        OutputDataset("et-empty-b", () => Iterator.empty)
      )
    )
    val out = newOut("handbuilt")
    val report = RunOutputs.write(p, FileSink(out)) match
      case Right(r) => r
      case Left(es) => fail(s"hand-built plan refused: $es")
    val mem = MemorySink()
    assert(RunOutputs.write(p, mem).isRight)
    val names = RunOutputs.names(p)
    assertEquals(tree(out), names.sorted)
    names.foreach { n =>
      assert(Arrays.equals(Files.readAllBytes(out.resolve(n)), mem.bytes(n)), s"$n differs")
    }
    val outputs = report.outputs.map(o => o.name -> o).toMap
    Vector("et-empty-a", "et-empty-b").map(RunOutputs.part).foreach { n =>
      assertEquals(Files.size(out.resolve(n)), 0L, n)
      assertEquals(outputs(n).records, 0, n)
      assertEquals(outputs(n).sha256, EmptySha, n)
      assert(readOnly(out.resolve(n)), s"$n is writable")
    }
    val un = RunOutputs.part("et-unicode")
    val bytes = Files.readAllBytes(out.resolve(un))
    val want = unicode.map(_ + "\n").mkString.getBytes(UTF_8)
    assert(Arrays.equals(bytes, want), "unicode bytes")
    assertEquals(recordLines(out.resolve(un)), unicode)
    assertEquals(outputs(un).records, unicode.size, "U+2028 / U+0085 must not count as records")
    assertEquals(outputs(un).sha256, hex(MessageDigest.getInstance("SHA-256").digest(bytes)))
    val text = strictUtf8(bytes)
    assert(text.codePoints.toArray.exists(_ > 0xffff), "no astral-plane code point")
    assert(text.contains("ë"), "the combining mark was normalized away")
    assert(Files.size(out.resolve(RunOutputs.ManifestFile)) > 0, "empty run manifest")
  }

  // ------------------------------------------------------------------ 3. failure semantics

  private type Snapshot = Vector[(String, Option[Vector[Byte]])]

  private final case class Setup(parent: Path, out: Path, before: Snapshot)

  private def setup(label: String): Setup =
    val parent = Files.createTempDirectory(s"et-c11-$label")
    Files.write(parent.resolve("sibling.txt"), "untouched é 🦀\n".getBytes(UTF_8))
    Files.write(parent.resolve("out.tmp"), "a look-alike sibling".getBytes(UTF_8))
    Files.createDirectories(parent.resolve("keep"))
    Files.write(parent.resolve("keep/inner.bin"), Array[Byte](0, 1, 2, -1))
    Setup(parent, parent.resolve("out"), snapshot(parent))

  private def assertOutsideUnchanged(s: Setup, why: String): Unit =
    val after = snapshot(s.parent).filterNot((rel, _) => rel == "out" || rel.startsWith("out/"))
    assertEquals(after, s.before, s"$why: a path outside the output directory changed")

  /** Checks an INCOMPLETE output directory; returns the findings before the INCOMPLETE one. */
  private def checkIncomplete(
      why: String,
      kind: String,
      s: Setup,
      result: Either[Vector[String], ?],
      complete: Vector[String],
      partial: Option[String]
  ): Vector[String] =
    val findings = result match
      case Left(fs) => fs
      case Right(_) => fail(s"$why: the failed write was accepted")
    assert(findings.nonEmpty)
    assert(
      findings.last.contains("INCOMPLETE") && findings.last.contains(s.out.toString),
      s"$why: last finding does not name the directory INCOMPLETE: $findings"
    )
    // the report temp file holds exactly the report bytes of the complete run
    val ref = reference(kind) + (RunOutputs.ReportTemp -> reference(kind)(RunOutputs.ReportFile))
    // exact file set (hidden files included): no stray report temp file, no extra file
    assertEquals(tree(s.out), (complete ++ partial).sorted, s"$why: files present")
    complete.foreach { n =>
      val p = s.out.resolve(n)
      assert(Arrays.equals(Files.readAllBytes(p), ref(n)), s"$why: completed $n differs")
      assert(readOnly(p), s"$why: completed $n is not sealed")
    }
    partial.foreach { n =>
      val p = s.out.resolve(n)
      val bytes = Files.readAllBytes(p)
      assert(Arrays.equals(bytes, ref(n)), s"$why: the bytes handed for $n differ")
      assert(!readOnly(p), s"$why: the failed $n was sealed as if complete")
    }
    if !complete.contains(RunOutputs.ManifestFile) then
      assert(!Files.exists(s.out.resolve(RunOutputs.ManifestFile)), s"$why: run manifest exists")
    assert(!Files.exists(s.out.resolve(RunOutputs.ReportFile)), s"$why: run report exists")
    assertOutsideUnchanged(s, why)
    findings.init

  private def parts(p: OutputPlan, n: Int): Vector[String] =
    p.datasets.take(n).map(d => RunOutputs.part(d.name))

  /** A FileSink whose streams, seals or publish are instrumented (publish delegates by default). */
  private final class Wrapped(
      inner: FileSink,
      onCreate: (String, OutputStream) => OutputStream,
      onSeal: String => Unit,
      onPublish: (FileSink, String, String) => Unit = (i, from, to) => i.publish(from, to)
  ) extends OutputSink:
    def incompleteFinding: String = inner.incompleteFinding
    def prepare(names: Vector[String]): Either[String, Unit] = inner.prepare(names)
    def create(name: String): OutputStream = onCreate(name, inner.create(name))
    def seal(name: String): Unit =
      inner.seal(name)
      onSeal(name)
    def publish(from: String, to: String): Unit = onPublish(inner, from, to)

  private final class FailingStream(os: OutputStream, failFlush: Boolean, failClose: Boolean)
      extends FilterOutputStream(os):
    override def write(b: Array[Byte], off: Int, len: Int): Unit = out.write(b, off, len)
    override def flush(): Unit =
      if failFlush then throw IOException("et: injected flush failure")
      out.flush()
    override def close(): Unit =
      super.close()
      if failClose then throw IOException("et: injected close failure")

  // The next two cases inject encoder failures into a HAND-BUILT plan (production plans are
  // validated by RunOutputs.plan before anything is written; see the plan-refusal test below), so
  // they exercise the writer's own defence, which RunOutputs.write still documents.
  test("hand-built RESEARCHER plan: Left findings in the LAST dataset; no manifest or report") {
    val kind = "RESEARCHER"
    val p = planOf(kind)
    val k = p.datasets.size - 1
    val d = p.datasets(k)
    assert(reference(kind)(RunOutputs.part(d.name)).nonEmpty, s"precondition: ${d.name} empty")
    val tail: Vector[Rec] = Vector(
      Left(Vector("et: injected finding 1")),
      Right("{\"never\":\"written\"}"),
      Left(Vector("et: injected finding 2"))
    )
    val bad = d.copy(records = () => d.records() ++ tail.iterator)
    val s = setup("enc-last")
    val r = RunOutputs.writeTo(s.out, p.copy(datasets = p.datasets.updated(k, bad)))
    val fs = checkIncomplete("enc-last", kind, s, r, parts(p, k), Some(RunOutputs.part(d.name)))
    assertEquals(fs, Vector("et: injected finding 1", "et: injected finding 2"))
  }

  test("hand-built RESEARCHER plan: an encoder exception mid-plan stops before later datasets") {
    val kind = "RESEARCHER"
    val p = planOf(kind)
    val k = p.datasets.indexWhere(_.name == "unresolved")
    assert(k > 0 && k < p.datasets.size - 1, s"precondition: unresolved at $k")
    val d = p.datasets(k)
    def throwing(prefix: Iterator[Rec]): Iterator[Rec] = new Iterator[Rec]:
      private var thrown = false
      def hasNext: Boolean = prefix.hasNext || !thrown
      def next(): Rec =
        if prefix.hasNext then prefix.next()
        else
          thrown = true
          throw IllegalStateException("et: injected encoder exception")
    val bad = d.copy(records = () => throwing(d.records()))
    val s = setup("enc-mid")
    val r = RunOutputs.write(p.copy(datasets = p.datasets.updated(k, bad)), FileSink(s.out))
    val fs = checkIncomplete("enc-mid", kind, s, r, parts(p, k), Some(RunOutputs.part(d.name)))
    assertEquals(fs.size, 1, fs.toString)
    assert(fs.head.startsWith(RunOutputs.part(d.name)), fs.head)
    assert(fs.head.contains("encoder failed"), fs.head)
    assert(fs.head.contains("et: injected encoder exception"), fs.head)
  }

  Vector("close" -> "WORK", "flush" -> "RESEARCHER").foreach { (mode, kind) =>
    test(s"$kind: an IO failure on $mode of the LAST dataset leaves no manifest or report") {
      val p = planOf(kind)
      val k = p.datasets.size - 1
      val last = RunOutputs.part(p.datasets(k).name)
      val s = setup(s"io-$mode")
      val sink = Wrapped(
        FileSink(s.out),
        (n, os) => if n == last then FailingStream(os, mode == "flush", mode == "close") else os,
        _ => ()
      )
      val r = RunOutputs.write(p, sink)
      val fs = checkIncomplete(s"io-$mode", kind, s, r, parts(p, k), Some(last))
      assert(fs.exists(_.contains(s"et: injected $mode failure")), fs.toString)
      assert(fs.forall(_.startsWith(last)), fs.toString)
    }
  }

  test("RESEARCHER: an interrupt flagged after the last dataset prevents the run manifest") {
    val kind = "RESEARCHER"
    val p = planOf(kind)
    val last = RunOutputs.part(p.datasets.last.name)
    val s = setup("int-flag")
    var flagged = false
    val sink = Wrapped(FileSink(s.out), (_, os) => os, n => if n == last then flagged = true)
    val r = RunOutputs.write(p, sink, () => flagged)
    val fs = checkIncomplete("int-flag", kind, s, r, parts(p, p.datasets.size), None)
    assertEquals(fs.size, 1, fs.toString)
    assert(fs.head.contains("interrupted") && fs.head.contains(RunOutputs.ManifestFile), fs.head)
  }

  test("WORK: a real thread interrupt after the last dataset: no manifest, flag kept") {
    val kind = "WORK"
    val p = planOf(kind)
    val last = RunOutputs.part(p.datasets.last.name)
    val s = setup("int-thread")
    val sink = Wrapped(
      FileSink(s.out),
      (_, os) => os,
      n => if n == last then Thread.currentThread().interrupt()
    )
    // the flag is read and cleared before any file is read back (interruptible channels)
    val (r, kept) =
      try
        val x = RunOutputs.write(p, sink)
        (x, Thread.interrupted())
      finally Thread.interrupted()
    assert(kept, "the writer cleared the interrupt flag")
    val fs = checkIncomplete("int-thread", kind, s, r, parts(p, p.datasets.size), None)
    assert(fs.exists(_.contains("interrupted")), fs.toString)
  }

  // ------------------------------------------------------------------ 3a. revised semantics

  test("WORK: a core-codec failure in the LAST decision is refused by plan, before any write") {
    val lp = right(LoadedPolicy.load(CandidateEntityKind.WORK, conf("WORK")))
    val c = ctx(CandidateEntityKind.WORK, Some(lp.policy))
    val v = verified(c11Data)
    val ds = Resolver.decide(v, c)
    assert(ds.size >= 2, s"precondition: ${ds.size} decisions")
    val k = ds.size - 1
    val bad = ds(k).copy(decision = ds(k).decision.copy(confidence = 2.0))
    val badFindings = Wire.encode(bad.decision) match
      case Left(fs) => fs.map(_.toString)
      case Right(_) => fail("the corrupted decision encodes")
    val decided = ds.updated(k, bad)
    val cr = Clustering.works(v, c, decided)
    val code = right(CodeIdentity.current(codeRevision, "clean"))
    val r = RunOutputs.plan(v, c, lp, codeRevision, decided, cr, Some(code))
    // a Left plan has nothing to write: no output directory, no INCOMPLETE finding
    assertEquals(r.left.toOption, Some(badFindings), r.toString)
  }

  test("WORK: an interrupt before anything is written creates no output directory") {
    val p = planOf("WORK")
    val s = setup("int-top")
    val r = RunOutputs.write(p, FileSink(s.out), () => true)
    val fs = r.left.getOrElse(fail("an interrupted write was accepted"))
    assertEquals(fs.size, 1, fs.toString)
    assert(fs.head.contains("interrupted"), fs.head)
    assert(!fs.head.contains("INCOMPLETE"), fs.head)
    assert(!Files.exists(s.out, LinkOption.NOFOLLOW_LINKS), "the output directory was created")
    assertEquals(snapshot(s.parent), s.before, "something was created")
  }

  test("RESEARCHER: a close failure of the report temp file leaves no run-report.json") {
    val kind = "RESEARCHER"
    val p = planOf(kind)
    val s = setup("io-report")
    val sink = Wrapped(
      FileSink(s.out),
      (n, os) => if n == RunOutputs.ReportTemp then FailingStream(os, false, true) else os,
      _ => ()
    )
    val r = RunOutputs.write(p, sink)
    val done = parts(p, p.datasets.size) :+ RunOutputs.ManifestFile
    val fs = checkIncomplete("io-report", kind, s, r, done, Some(RunOutputs.ReportTemp))
    assertEquals(fs.size, 1, fs.toString)
    assert(fs.head.startsWith(RunOutputs.ReportTemp), fs.head)
    assert(fs.head.contains("et: injected close failure"), fs.head)
  }

  test("WORK: a publish failure leaves the sealed report temp file and no run-report.json") {
    val kind = "WORK"
    val p = planOf(kind)
    val s = setup("publish")
    val sink = Wrapped(
      FileSink(s.out),
      (_, os) => os,
      _ => (),
      (_, _, _) => throw IOException("et: injected publish failure")
    )
    val r = RunOutputs.write(p, sink)
    val done = parts(p, p.datasets.size) :+ RunOutputs.ManifestFile :+ RunOutputs.ReportTemp
    val fs = checkIncomplete("publish", kind, s, r, done, None)
    assertEquals(fs.size, 1, fs.toString)
    assert(fs.head.startsWith(s"${RunOutputs.ReportFile}: cannot be published"), fs.head)
    assert(fs.head.contains("et: injected publish failure"), fs.head)
  }

  test("RESEARCHER: publish never replaces a run-report.json that appeared meanwhile") {
    val kind = "RESEARCHER"
    val p = planOf(kind)
    val s = setup("race")
    val foreign = "{\"foreign\":true}\n".getBytes(UTF_8)
    val sink = Wrapped(
      FileSink(s.out),
      (_, os) => os,
      _ => (),
      (i, from, to) => {
        Files.write(i.path(to), foreign, StandardOpenOption.CREATE_NEW)
        i.publish(from, to)
      }
    )
    val r = RunOutputs.write(p, sink)
    val fs = r.left.getOrElse(fail("publishing over an existing run-report.json was accepted"))
    assert(fs.last.contains("INCOMPLETE") && fs.last.contains(s.out.toString), fs.toString)
    assert(fs.exists(_.startsWith(s"${RunOutputs.ReportFile}: cannot be published")), fs.toString)
    val existing = Files.readAllBytes(s.out.resolve(RunOutputs.ReportFile))
    assert(Arrays.equals(existing, foreign), "the existing run-report.json was replaced")
    val ref = reference(kind)
    val temp = s.out.resolve(RunOutputs.ReportTemp)
    assert(Arrays.equals(Files.readAllBytes(temp), ref(RunOutputs.ReportFile)), "temp bytes")
    assert(readOnly(temp), "the complete report temp file is not sealed")
    val done = parts(p, p.datasets.size) :+ RunOutputs.ManifestFile
    assertEquals(tree(s.out), (done :+ RunOutputs.ReportTemp :+ RunOutputs.ReportFile).sorted)
    done.foreach { n =>
      assert(Arrays.equals(Files.readAllBytes(s.out.resolve(n)), ref(n)), s"$n differs")
    }
    assertOutsideUnchanged(s, "race")
  }

  // ------------------------------------------------------------------ 3b. existing-output refusal

  private val refusals: Vector[(String, String, Path => Unit)] = Vector(
    (
      "a non-empty directory",
      "is not empty",
      out => {
        Files.createDirectories(out.resolve("nested"))
        Files.write(out.resolve("run-report.json"), "{\"old\":true}\n".getBytes(UTF_8))
        Files.write(out.resolve("nested/x.bin"), Array[Byte](9, 8, 7))
        ()
      }
    ),
    (
      "a regular file",
      "is not a directory",
      out => {
        Files.write(out, "existing é 🦀\n".getBytes(UTF_8))
        ()
      }
    ),
    (
      "a directory holding only a hidden file",
      "is not empty",
      out => {
        Files.createDirectories(out)
        Files.write(out.resolve(".hidden"), "h".getBytes(UTF_8))
        ()
      }
    )
  )

  refusals.foreach { (what, finding, make) =>
    test(s"WORK: an output path that is $what is refused; every existing byte unchanged") {
      val s = setup("refuse")
      make(s.out)
      val before = snapshot(s.parent)
      val cli = RunResolution.run(argVec("WORK", inputDirs, s.out))
      assert(cli.left.exists(_.exists(_.contains(finding))), s"run: $cli")
      assertEquals(snapshot(s.parent), before, s"$what: run changed something")
      val w = RunOutputs.writeTo(s.out, planOf("WORK"))
      assert(w.left.exists(_.exists(_.contains(finding))), s"writeTo: $w")
      assertEquals(snapshot(s.parent), before, s"$what: writeTo changed something")
    }
  }

  // ------------------------------------------------------------------ 4. bounded buffering

  // 200 bytes of UTF-8 per record: 24 bytes of JSON, 10 x 2-byte, 5 x 4-byte, 136 x 1-byte
  private val BigPad = "é" * 10 + "🦀" * 5 + "x" * 136

  private def bigLine(i: Int): String =
    val n = f"$i%09d"
    s"""{"i":$n,"pad":"$BigPad"}"""

  /** Writes `p0` with one generated dataset through `sink`; returns the result and the peak heap
    * growth over the baseline (System.gc() then used memory, sampled inside the iterator).
    */
  private def streamed(
      p0: OutputPlan,
      records: Int,
      sink: OutputSink
  ): (Either[Vector[String], RunReport], Long) =
    val rt = Runtime.getRuntime
    def used(): Long =
      System.gc()
      rt.totalMemory - rt.freeMemory
    val baseline = used()
    var peak = baseline
    val big = OutputDataset(
      "et-large",
      () =>
        Iterator.range(0, records).map { i =>
          if i % 50000 == 0 then peak = math.max(peak, used())
          Right(bigLine(i))
        }
    )
    val r = RunOutputs.write(p0.copy(datasets = Vector(big)), sink, () => false)
    peak = math.max(peak, used())
    (r, peak - baseline)

  test("bounded heap: >= 300 MB through RunOutputs.write + FileSink; MemorySink control grows") {
    assertEquals(bigLine(0).getBytes(UTF_8).length, 200)
    val p0 = planOf("WORK")
    val name = RunOutputs.part("et-large")
    val n = 1500000
    val dir = Files.createTempDirectory("et-c11-big")
    val out = dir.resolve("out")
    try
      val (r, growth) = streamed(p0, n, FileSink(out))
      val report = r match
        case Right(x) => x
        case Left(es) => fail(s"large write refused: $es")
      assertEquals(tree(out), Vector(RunOutputs.ManifestFile, name, RunOutputs.ReportFile).sorted)
      val o = report.outputs.find(_.name == name).getOrElse(fail("no large output"))
      val (h, newlines, size) = independent(out.resolve(name))
      val md = MessageDigest.getInstance("SHA-256")
      (0 until n).foreach(i => md.update((bigLine(i) + "\n").getBytes(UTF_8)))
      assertEquals(size, n.toLong * 201)
      assert(size >= 300000000L, s"only $size bytes")
      assertEquals(o.records, n)
      assertEquals(newlines, n.toLong)
      assertEquals(o.sha256, h)
      assertEquals(h, hex(md.digest()))
      assert(growth < 64 * MiB, s"heap grew by $growth bytes while writing $size bytes")
    finally deleteTree(dir)
    // negative control: the same plan through the whole-file MemorySink on ~150 MB
    val m = 750000
    val sink = MemorySink()
    val (mr, mGrowth) = streamed(p0, m, sink)
    assert(mr.isRight, mr.toString)
    assert(
      mGrowth > 2 * 64 * MiB,
      s"the measurement did not detect a buffered ${m.toLong * 201}-byte dataset: $mGrowth"
    )
    assertEquals(sink.bytes(name).length.toLong, m.toLong * 201)
  }

  // ------------------------------------------------------------------ 5. opt-in fixture export

  test("opt-in: export the c11 fixture input run directories (scholarchain.er.c11.fixtureOut)") {
    val prop = sys.props.get(FixtureOutProperty)
    assume(prop.isDefined, s"set -D$FixtureOutProperty=<a path that does not exist yet>")
    val root = Paths.get(prop.get).toAbsolutePath.normalize
    assert(
      !Files.exists(root, LinkOption.NOFOLLOW_LINKS),
      s"$root already exists; give a path that does not exist yet"
    )
    Files.createDirectories(root)
    val dirs = writeInputRuns(root.resolve("inputs"))
    kinds.foreach { kind =>
      val config = conf(kind).toAbsolutePath.normalize
      val listing = root.resolve(s"${kind.toLowerCase}.txt")
      val text = Vector(
        s"kind=$kind",
        s"config=$config",
        s"runDir=${dirs(0)}",
        s"runDir=${dirs(1)}",
        s"runId=${runIds(kind)}",
        s"createdAt=$runCreatedAt",
        s"codeRevision=$codeRevision",
        "treeState=clean"
      ).mkString("", "\n", "\n")
      Files.write(listing, text.getBytes(UTF_8), StandardOpenOption.CREATE_NEW)
      println(s"c11 fixture $kind: listing $listing")
      println(s"c11 fixture $kind: config $config")
    }
    dirs.foreach(d => println(s"c11 fixture input run dir: $d"))
  }
