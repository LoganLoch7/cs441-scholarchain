package scholarchain.entityresolutiontests

import java.io.BufferedOutputStream
import java.nio.charset.StandardCharsets.{ISO_8859_1, UTF_8}
import java.nio.file.{Files, LinkOption, Path, Paths, StandardCopyOption, StandardOpenOption}
import java.security.{DigestOutputStream, MessageDigest}
import java.util.{Arrays, HexFormat}

import scala.collection.mutable
import scala.jdk.CollectionConverters.*
import scala.util.Try

import scholarchain.core.blocking.{CandidateEntityKind, CandidatePair, CandidatePairId, RefKind}
import scholarchain.core.enums.{MatchOutcome, UpstreamDataset, UpstreamRefOutcome}
import scholarchain.core.id.MatchDecisionId
import scholarchain.core.json.{ScholarJson, Wire}
import scholarchain.core.model.{CanonicalResearcher, MatchDecision, SourceRefMembership, WorkLink}
import scholarchain.core.provenance.RunManifest
import scholarchain.entityresolution.resolve.{ResearcherClusterMember, RunOutputs, RunResolution}
import scholarchain.entityresolution.resolve.WorkCluster
import scholarchain.entityresolution.upstream.{ExportCoreLinks, ProjectionReport}
import scholarchain.entityresolutiontests.ErKit.*

// HA30, independent adversarial verification of the c12 streaming ER-input reading of the upstream
// projection (ExportCoreLinks). Angles not covered by the owner's ErRunReaderStreamingSuite /
// JsonLinesScanSuite (which use the module's ReviewFixtures and compare with a legacy reader):
//   - end to end on real ER runs of an independent ErKit fixture whose RESEARCHER and WORK runs
//     both decide ACCEPTED, REJECTED, UNRESOLVED and CONFLICT pairs: complete outputs, status and
//     confidence copied from the source cluster, decisions of the right run, no DBLP_MENTION row,
//     every (dataset, classification) stage count present with zeros;
//   - a RESEARCHER match-decision file AMPLIFIED to > 3 read buffers with valid synthetic REJECTED
//     decisions (accepted; identical rows; UNMATCHED + n), then tampered: one byte in a middle line
//     (run report digest; pinned digest), a codec-invalid decision no cluster row names, a
//     truncated unterminated last line, a carriage return, a 4-byte UTF-8 sequence split exactly
//     at the 64 KiB read boundary (valid: accepted; invalid continuation: refused);
//   - a pinned list naming the runs through a parent directory of absolute symlinks (as the
//     integration run does): accepted, outputs byte-identical to a real common-parent copy;
//   - an opt-in generator of a large projection input pair (-Dscholarchain.er.c12.largeOut).
// Synthetic records only; every file lives in a temporary directory, except the opt-in output.
class ProjectionReadingAdversarialSuite extends munit.FunSuite:
  override def munitTimeout: scala.concurrent.duration.Duration =
    scala.concurrent.duration.Duration(60, "min")

  private val kinds = Vector("RESEARCHER", "WORK")
  private val erRunIds: Map[String, String] = Map(
    "RESEARCHER" -> "run-c1200000-0000-4000-8000-000000000001",
    "WORK" -> "run-c1200000-0000-4000-8000-000000000002"
  )
  private val projRun = "run-c1200000-0000-4000-8000-000000000003"
  private val erCreatedAt = "2026-11-17T10:00:00Z"
  private val projCreatedAt = "2026-11-17T11:00:00Z"
  private val inventory = "c12-ha30-et-adversarial"

  private val Decisions = RunOutputs.part("match-decision")
  private val Rejected = RunOutputs.part("rejected")
  private val Canonical = RunOutputs.part("canonical-researcher")
  private val Members = RunOutputs.part("researcher-cluster-member")
  private val Clusters = RunOutputs.part("work-cluster")
  private val WL = ExportCoreLinks.WorkLinkDataset
  private val SM = ExportCoreLinks.MembershipDataset
  // JsonLinesScan.BufferBytes (package-private to the module): the reader's 64 KiB read buffer
  private val Buffer = 1 << 16
  // synthetic decisions of the in-suite amplification: about 450 KB, more than 6 read buffers
  private val SmallN = 300
  private val TargetLineBytes = 1500
  // padding rules in every synthetic line, even when the template alone exceeds the target
  private val MinPads = 4
  private val LargeOutProperty = "scholarchain.er.c12.largeOut"
  private val LargeNProperty = "scholarchain.er.c12.largeN"
  private val PadRule = "c12.synthetic.evidence."

  // ------------------------------------------------------------------ fixture (as the c11 suite)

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
  private val titleU1 = "Graph Sketches for Unicode Streams 東京 🦀"
  private val titleC2 = "Conflicting Identifiers in Résumé Graphs 𠀋"
  private val titleD5 = "Ørsted Currents in Ærø Microgrids 𠀋"
  private val zoe = "Zoë Brontë" -> noIds
  private val mateus = "Mateus Conceição" -> noIds

  // The c11 adversarial fixture: both kinds decide ACCEPTED, REJECTED, UNRESOLVED and CONFLICT
  // pairs (asserted again below), and the RESEARCHER run has DBLP_MENTION member rows.
  private val c12Data = Data(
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
      s"dblp:$k2" -> s"openalex:$o2",
      s"dblp:$k3" -> s"openalex:$o3",
      s"dblp:$k4" -> s"openalex:$o4",
      mention(k1, 2) -> oaAuthor(o1, 2),
      mention(k4, 1) -> oaAuthor(o4, 1),
      mention(k5, 1) -> oaAuthor(o5, 1)
    )
  )

  private def conf(kind: String): Path =
    policyFile(s"er-resolution-v1.p0r12.${kind.toLowerCase}.conf")

  private def inputRunsBelow(root: Path): Vector[Path] =
    val (s, b) = writeRuns(root, c12Data)
    Vector(s, b)

  private lazy val inputDirs: Vector[Path] =
    inputRunsBelow(Files.createTempDirectory("et-c12-inputs"))

  /** Writes one RESEARCHER and one WORK ER run (RunResolution) below `parent`. */
  private def writeErPair(parent: Path, inputs: Vector[Path]): Path =
    Files.createDirectories(parent)
    kinds.foreach { kind =>
      val args = Vector(
        "--kind",
        kind,
        "--config",
        conf(kind).toString,
        "--out",
        parent.resolve(kind.toLowerCase).toString,
        "--code-revision",
        codeRevision,
        "--run-id",
        erRunIds(kind),
        "--created-at",
        erCreatedAt,
        "--tree-state",
        "clean"
      ) ++ inputs.map(_.toString)
      RunResolution.run(args) match
        case Right(_) => ()
        case Left(es) => fail(s"$kind: ER run refused: ${es.take(10).mkString("; ")}")
    }
    parent

  private lazy val basePair: Path =
    writeErPair(Files.createTempDirectory("et-c12-pair").resolve("pair"), inputDirs)

  // ------------------------------------------------------------------ files, pins, projection

  private def regularFiles(dir: Path): Vector[Path] =
    val s = Files.walk(dir)
    try s.iterator().asScala.filter(Files.isRegularFile(_)).toVector.sortBy(_.toString)
    finally s.close()

  private def tree(dir: Path): Vector[String] =
    regularFiles(dir).map(p => dir.relativize(p).toString).sorted

  /** SHA-256 of a file, streamed in 1 MiB chunks (files may be about 1 GB). */
  private def fileSha(p: Path): String =
    val md = MessageDigest.getInstance("SHA-256")
    val in = Files.newInputStream(p)
    try
      val buf = new Array[Byte](1 << 20)
      var n = in.read(buf)
      while n >= 0 do
        md.update(buf, 0, n)
        n = in.read(buf)
    finally in.close()
    HexFormat.of().formatHex(md.digest())

  private def fileLines(p: Path): Vector[String] =
    new String(Files.readAllBytes(p), UTF_8).split("\n", -1).toVector.filter(_.nonEmpty)

  private def runsOf(parent: Path): Vector[(String, Path)] =
    Vector("researcher" -> parent.resolve("researcher"), "work" -> parent.resolve("work"))

  /** `sha256sum` lines (`./researcher/...`, `./work/...`) of every file of the named run
    * directories; the directories may be reached through a different parent than the pin root.
    */
  private def pinTextOf(runs: Vector[(String, Path)]): String =
    runs.flatMap { (name, dir) =>
      regularFiles(dir).map(p => s"${fileSha(p)}  ./$name/${dir.relativize(p)}\n")
    }.mkString

  private def pinText(parent: Path): String = pinTextOf(runsOf(parent))

  private def pinFile(text: String): Path =
    val f = Files.createTempDirectory("et-c12-pin").resolve("pinned.sha256")
    Files.write(f, text.getBytes(UTF_8))
    f

  private def copyFile(src: Path, dst: Path): Unit =
    Files.createDirectories(dst.getParent)
    val in = Files.newInputStream(src)
    try
      val out = Files.newOutputStream(dst, StandardOpenOption.CREATE_NEW)
      try in.transferTo(out)
      finally out.close()
    finally in.close()

  private def copyTree(src: Path, dst: Path): Unit =
    regularFiles(src).foreach(p => copyFile(p, dst.resolve(src.relativize(p).toString)))

  /** A writable copy of an ER pair below a new temporary parent (files copied one by one). */
  private def copyPair(parent: Path): Path =
    val dst = Files.createTempDirectory("et-c12-copy")
    runsOf(parent).foreach((name, dir) => copyTree(dir, dst.resolve(name)))
    dst

  private def exportArgs(parent: Path, pinned: Path, out: Path): Vector[String] =
    Vector(
      "--researcher-run",
      parent.resolve("researcher").toString,
      "--work-run",
      parent.resolve("work").toString,
      "--pinned-sha256",
      pinned.toString,
      "--out",
      out.toString,
      "--code-revision",
      codeRevision,
      "--tree-state",
      "dirty",
      "--candidate-inventory",
      inventory,
      "--run-id",
      projRun,
      "--created-at",
      projCreatedAt
    )

  private def newOut(): Path = Files.createTempDirectory("et-c12-out").resolve("out")

  private def exportTo(parent: Path, pinned: Path, out: Path): Path =
    ExportCoreLinks.run(exportArgs(parent, pinned, out)) match
      case Right(_) => out
      case Left(es) => fail(s"projection refused: ${es.take(10).mkString("\n")}")

  private def exported(parent: Path, pinned: Path): Path = exportTo(parent, pinned, newOut())

  private lazy val basePinned: Path = pinFile(pinText(basePair))
  private lazy val baseOut: Path = exported(basePair, basePinned)

  /** The projection refuses: one finding contains every `expect` text; nothing is written. */
  private def refusedWith(parent: Path, pinned: Path, expect: Vector[String]): Vector[String] =
    val o = newOut()
    val fs = ExportCoreLinks.run(exportArgs(parent, pinned, o)) match
      case Right(_)   => fail(s"accepted; expected a refusal naming ${expect.mkString(" + ")}")
      case Left(errs) => errs
    assert(fs.exists(f => expect.forall(f.contains)), s"want $expect in:\n${fs.mkString("\n")}")
    assert(!Files.exists(o, LinkOption.NOFOLLOW_LINKS), "the output directory was created")
    val s = Files.list(o.getParent)
    try assertEquals(s.count(), 0L, "something was written next to the output path")
    finally s.close()
    fs

  private def report(out: Path): ProjectionReport =
    ScholarJson.read[ProjectionReport](
      new String(Files.readAllBytes(out.resolve(ExportCoreLinks.ReportFile)), UTF_8)
    )

  private def links(out: Path): Vector[WorkLink] =
    fileLines(out.resolve(ExportCoreLinks.part(WL))).map(l => right(Wire.decode[WorkLink](l)))

  private def memberships(out: Path): Vector[SourceRefMembership] =
    fileLines(out.resolve(ExportCoreLinks.part(SM)))
      .map(l => right(Wire.decode[SourceRefMembership](l)))

  private def decisionsOf(run: Path): Vector[MatchDecision] =
    fileLines(run.resolve(Decisions)).map(l => right(Wire.decode[MatchDecision](l)))

  private def stageCounts(r: ProjectionReport): Map[String, Long] =
    r.stageCounts.map(c => c.counter -> c.value).toMap

  // the diagnostic of source-ref-membership references whose decisions are all REJECTED
  private val RejectedKey =
    Vector(UpstreamDataset.SOURCE_REF_MEMBERSHIP.prefix, "UNMATCHED", "decisions:REJECTED")

  private def rejectedDiag(r: ProjectionReport): Int =
    r.diagnostics.find(_.key == RejectedKey).fold(0)(_.count)

  private def sameRows(out: Path, reference: Path, why: String): Unit =
    Vector(WL, SM).map(ExportCoreLinks.part).foreach { n =>
      val a = Files.readAllBytes(out.resolve(n))
      val b = Files.readAllBytes(reference.resolve(n))
      assert(Arrays.equals(a, b), s"$why: $n differs from the unamplified projection")
    }

  // ------------------------------------------------------------------ run report rewriting

  private def updateReport(run: Path)(f: ujson.Value => Unit): Unit =
    val rp = run.resolve(RunOutputs.ReportFile)
    val rep = ujson.read(new String(Files.readAllBytes(rp), UTF_8))
    f(rep)
    Files.write(rp, (ujson.write(rep, indent = 2) + "\n").getBytes(UTF_8))

  /** Records the current SHA-256 of `name` in the run report (records unchanged). */
  private def reportDigest(run: Path, name: String): Unit =
    val sha = fileSha(run.resolve(name))
    updateReport(run)(rep =>
      rep("outputs").arr.foreach(o => if o("name").str == name then o("sha256") = ujson.Str(sha))
    )

  private def bump(rows: mutable.ArrayBuffer[ujson.Value], key: Vector[String], n: Int): Unit =
    rows.find(_("key").arr.map(_.str).toVector == key) match
      case Some(r) => r("count") = ujson.Num(r("count").num + n)
      case None    =>
        rows += ujson.Obj(
          "key" -> ujson.Arr(key.map(k => ujson.Str(k): ujson.Value)*),
          "count" -> ujson.Num(n.toDouble)
        )

  // ------------------------------------------------------------------ synthetic REJECTED decisions

  /** The first REJECTED decision of a RESEARCHER run between a DBLP mention and a source author:
    * the template of every synthetic decision (policy version, run ID, provenance, features and
    * reason codes are kept; only the endpoints, ID, pair support and padding rules change).
    */
  private def templateOf(run: Path): MatchDecision =
    decisionsOf(run)
      .find { d =>
        d.decision == MatchOutcome.REJECTED &&
        Set(d.sourceId.value, d.targetId.value).map(_.takeWhile(_ != ':')) ==
          Set("mention", "source-author")
      }
      .getOrElse(fail(s"precondition: no REJECTED mention x source-author decision in $run"))

  /** Synthetic REJECTED decision `i`: fresh endpoints (a DBLP mention of an invented key and an
    * OpenAlex source author of an invented work, in no cluster), the core MatchDecisionId formula
    * for the template's run and policy, and `padRules` evidence rules of 64 hex digits each.
    */
  private final class Synth(val template: MatchDecision, val padRules: Int):
    private val md = MessageDigest.getInstance("SHA-256")
    private def hex(s: String): String = HexFormat.of().formatHex(md.digest(s.getBytes(UTF_8)))

    def endpoints(i: Int): (String, String) =
      (f"mention:dblp:conf/c12syn/S$i%08d#1", f"source-author:openalex:W97$i%08d#1")

    def decision(i: Int, shift: String = ""): MatchDecision =
      val (x, y) = endpoints(i)
      val (a, b) = CandidatePair
        .canonical(ref(x), ref(y))
        .getOrElse(fail(s"synthetic endpoints $x, $y have no canonical pair"))
      val pads = (1 to padRules).toVector.map(j => f"$PadRule$j%02d=${hex(s"c12/$i/$j")}")
      val pair = CandidatePairId.of(CandidateEntityKind.RESEARCHER, a, b)
      template.copy(
        decisionId = MatchDecisionId.of(a, b, template.policyVersion, template.runId),
        sourceId = a,
        targetId = b,
        rulesFired = template.rulesFired ++ pads ++
          Option.when(shift.nonEmpty)(s"c12.synthetic.shift=$shift"),
        provenance = template.provenance.copy(supportRef = Some(pair.value))
      )

    /** The core-codec line of decision `i` (the codec validates the record). */
    def line(i: Int, shift: String = ""): String =
      Wire.encode(decision(i, shift)) match
        case Right(l) => l
        case Left(fs) => fail(s"synthetic decision $i fails the core codec: ${fs.mkString("; ")}")

  /** A [[Synth]] whose lines are about `target` bytes long (newline included), with at least
    * [[MinPads]] padding rules: the template alone may already exceed `target`, and the tamper and
    * boundary tests need padding hex runs in every synthetic line.
    */
  private def synthFor(template: MatchDecision, target: Int): Synth =
    val bare = Synth(template, 0).line(0).getBytes(UTF_8).length
    val one = Synth(template, 1).line(0).getBytes(UTF_8).length - bare
    val pads = math.round((target - 1 - bare).toDouble / one).toInt
    val s = Synth(template, math.max(MinPads, pads))
    assert(s.line(0).contains(PadRule + "01="), "precondition: no padding rule in a synthetic line")
    s

  /** Appends `n` synthetic REJECTED decisions to the match-decision AND rejected datasets of a
    * writable RESEARCHER run, streaming (nothing is held but one line), then makes the run report
    * consistent: both outputs' sha256 and records, the decisions [REJECTED, path] count and the
    * template's reasonCodes counts. The run manifest lists no output digest and is unchanged.
    * `shift`, when non-empty, adds one rule to the first synthetic line only (moves the layout).
    */
  private def amplify(run: Path, n: Int, synth: Synth, shift: String = ""): Unit =
    val names = Vector(Decisions, Rejected)
    val digests = names.map(_ => MessageDigest.getInstance("SHA-256"))
    val temps = names.map(nm => run.resolve(s"c12-amplify-${nm.takeWhile(_ != '/')}.tmp"))
    val outs = names.indices.toVector.map { k =>
      val orig = Files.readAllBytes(run.resolve(names(k)))
      assert(orig.isEmpty || orig.last == '\n'.toByte, s"${names(k)} has no final newline")
      val file = Files.newOutputStream(temps(k), StandardOpenOption.CREATE_NEW)
      val os = DigestOutputStream(BufferedOutputStream(file, 1 << 20), digests(k))
      os.write(orig)
      os
    }
    try
      var i = 0
      while i < n do
        val bytes = (synth.line(i, if i == 0 then shift else "") + "\n").getBytes(UTF_8)
        outs.foreach(_.write(bytes))
        i += 1
    finally outs.foreach(_.close())
    names.indices.foreach(k =>
      Files.move(temps(k), run.resolve(names(k)), StandardCopyOption.REPLACE_EXISTING)
    )
    val shas = names.zip(digests.map(d => HexFormat.of().formatHex(d.digest()))).toMap
    val path = synth.template.rulesFired
      .find(_.startsWith("path:"))
      .map(_.drop(5))
      .getOrElse(fail("precondition: the template has no path rule"))
    updateReport(run) { rep =>
      rep("outputs").arr.foreach { o =>
        shas.get(o("name").str).foreach { s =>
          o("sha256") = ujson.Str(s)
          o("records") = ujson.Num(o("records").num + n)
        }
      }
      bump(rep("decisions").arr, Vector(MatchOutcome.REJECTED.toString, path), n)
      synth.template.reasonCodes.foreach(c => bump(rep("reasonCodes").arr, Vector(c), n))
    }

  private lazy val synth: Synth =
    synthFor(templateOf(basePair.resolve("researcher")), TargetLineBytes)

  /** A writable copy of the base pair whose RESEARCHER decisions are amplified by `n`. */
  private def amplifiedCopy(n: Int, shift: String = ""): Path =
    val c = copyPair(basePair)
    amplify(c.resolve("researcher"), n, synth, shift)
    c

  private def lineStarts(b: Array[Byte]): Vector[Int] =
    0 +: b.indices.filter(i => b(i) == '\n'.toByte && i + 1 < b.length).map(_ + 1).toVector

  private def lineBounds(b: Array[Byte], off: Int): (Int, Int) =
    var s = off
    while s > 0 && b(s - 1) != '\n'.toByte do s -= 1
    var e = off
    while e < b.length && b(e) != '\n'.toByte do e += 1
    (s, e)

  private def lineAt(b: Array[Byte], off: Int): String =
    val (s, e) = lineBounds(b, off)
    new String(b, s, e - s, UTF_8)

  private val PadHex = """c12\.synthetic\.evidence\.\d{2}=([0-9a-f]{64})""".r

  /** True when bytes [from, until) lie inside the hex digits of one padding rule. */
  private def insidePad(b: Array[Byte], from: Int, until: Int): Boolean =
    val (s, e) = lineBounds(b, from)
    until <= e && PadHex
      .findAllMatchIn(new String(b, s, e - s, ISO_8859_1))
      .exists(m => s + m.start(1) <= from && until <= s + m.end(1))

  // ------------------------------------------------------------------ 1. end to end

  test("end to end: complete outputs; rows copy their cluster; right runs; zero counts kept") {
    val out = baseOut
    val names = Vector(RunOutputs.ManifestFile, ExportCoreLinks.part(WL), ExportCoreLinks.part(SM))
    assertEquals(tree(out), (names :+ ExportCoreLinks.ReportFile).sorted, "output file set")
    val rep = report(out)
    assertEquals(rep.outputs.map(_.name), names)
    rep.outputs.foreach { o =>
      val p = out.resolve(o.name)
      assertEquals(fileSha(p), o.sha256, o.name)
      assertEquals(fileLines(p).size, o.records, o.name)
    }
    assertEquals(rep.erRuns.map(_.runId), Vector(erRunIds("RESEARCHER"), erRunIds("WORK")))

    val rDir = basePair.resolve("researcher")
    val wDir = basePair.resolve("work")
    val rDec = decisionsOf(rDir).map(d => d.decisionId.value -> d).toMap
    val wDec = decisionsOf(wDir).map(d => d.decisionId.value -> d).toMap
    Vector("RESEARCHER" -> rDec, "WORK" -> wDec).foreach { (kind, ds) =>
      val have = ds.values.map(_.decision).toSet
      Vector(
        MatchOutcome.ACCEPTED,
        MatchOutcome.REJECTED,
        MatchOutcome.UNRESOLVED,
        MatchOutcome.CONFLICT
      ).foreach(o => assert(have(o), s"precondition: $kind has no $o decision"))
    }
    assert(rDec.keySet.intersect(wDec.keySet).isEmpty, "precondition: shared decision IDs")
    def openEnds(ds: Map[String, MatchDecision]): Set[String] =
      ds.values
        .filter(d => d.decision == MatchOutcome.CONFLICT || d.decision == MatchOutcome.UNRESOLVED)
        .flatMap(d => Vector(d.sourceId.value, d.targetId.value))
        .toSet

    // work links: one per SOURCE_WORK member, status and confidence of its cluster
    val clusters = fileLines(wDir.resolve(Clusters)).map(ScholarJson.read[WorkCluster](_))
    val byWork = clusters.map(w => w.workId -> w).toMap
    val sourceWorks = clusters.flatMap(_.members.filter(_.refKind == RefKind.SOURCE_WORK))
    val ls = links(out)
    assert(ls.nonEmpty, "precondition: the fixture yields work links")
    assertEquals(ls.map(_.linkedRef.value).toSet, sourceWorks.map(_.ref).toSet)
    assertEquals(ls.size, sourceWorks.size)
    ls.foreach { l =>
      val at = s"work link ${l.linkedRef.value}"
      val w = byWork.getOrElse(l.workId.value, fail(s"$at: no cluster ${l.workId.value}"))
      assertEquals(l.clusterIdentityStatus, w.identityStatus, at)
      assertEquals(l.clusterIdentityConfidence, w.identityConfidence, at)
      val m = w.members.find(_.ref == l.linkedRef.value).getOrElse(fail(s"$at: not a member"))
      assertEquals(m.joinedBy, Some(l.matchDecisionId.value), at)
      assertEquals(l.erRunId.value, erRunIds("WORK"), at)
      val d = wDec.getOrElse(l.matchDecisionId.value, fail(s"$at: not a WORK run decision"))
      assertEquals(d.runId.value, erRunIds("WORK"), at)
      assertEquals(d.decision, MatchOutcome.ACCEPTED, s"$at: joined by a non-ACCEPTED decision")
      assertEquals(l.decision, d.decision, at)
      assertEquals(l.decisionConfidence, d.confidence, at)
      assert(!rDec.contains(l.matchDecisionId.value), s"$at: names a RESEARCHER decision")
    }
    val wOpen = openEnds(wDec) -- sourceWorks.map(_.ref).toSet
    assert(ls.forall(l => !wOpen(l.linkedRef.value)), "a CONFLICT/UNRESOLVED endpoint was linked")

    // memberships: one per SOURCE_AUTHOR / SOURCE_PERSON member row, never a DBLP mention
    val canonical = fileLines(rDir.resolve(Canonical))
      .map(l => right(Wire.decode[CanonicalResearcher](l)))
      .map(c => c.researcherId.value -> c)
      .toMap
    val rows = fileLines(rDir.resolve(Members)).map(ScholarJson.read[ResearcherClusterMember](_))
    assert(rows.exists(_.refKind == RefKind.DBLP_MENTION), "precondition: mention member rows")
    val sourceRows =
      rows.filter(m => m.refKind == RefKind.SOURCE_AUTHOR || m.refKind == RefKind.SOURCE_PERSON)
    val ms = memberships(out)
    assert(ms.nonEmpty, "precondition: the fixture yields memberships")
    assertEquals(
      ms.map(m => (m.researcherId.value, m.ref.value)).toSet,
      sourceRows.map(m => (m.researcherId, m.ref)).toSet
    )
    assertEquals(ms.size, sourceRows.size)
    assert(!ms.exists(_.ref.value.startsWith("mention:")), "a DBLP_MENTION became a membership")
    ms.foreach { m =>
      val at = s"membership ${m.ref.value}"
      val c = canonical.getOrElse(m.researcherId.value, fail(s"$at: no canonical researcher"))
      assertEquals(m.researcherIdentityStatus, c.identityStatus, at)
      assertEquals(m.researcherIdentityConfidence, c.identityConfidence, at)
      val row = sourceRows.find(r => r.ref == m.ref.value).getOrElse(fail(s"$at: no member row"))
      assertEquals(row.joinedBy, Some(m.joinedBy.value), at)
      assertEquals(m.erRunId.value, erRunIds("RESEARCHER"), at)
      val d = rDec.getOrElse(m.joinedBy.value, fail(s"$at: not a RESEARCHER run decision"))
      assertEquals(d.runId.value, erRunIds("RESEARCHER"), at)
      assertEquals(d.decision, MatchOutcome.ACCEPTED, s"$at: joined by a non-ACCEPTED decision")
      assert(!wDec.contains(m.joinedBy.value), s"$at: names a WORK decision")
    }
    val rOpen = openEnds(rDec) -- sourceRows.map(_.ref).toSet
    assert(ms.forall(m => !rOpen(m.ref.value)), "a CONFLICT/UNRESOLVED endpoint got a membership")

    // every classification of both datasets, zeros included, in the report and the manifest
    val counters = for
      ds <- UpstreamDataset.values.toVector
      o <- UpstreamRefOutcome.values.toVector
    yield o.counter(ds)
    assertEquals(rep.stageCounts.map(_.counter), counters)
    assert(rep.stageCounts.exists(_.value == 0L), "no zero count is reported")
    val counted = stageCounts(rep)
    val linked = UpstreamRefOutcome.LINKED
    assertEquals(counted(linked.counter(UpstreamDataset.WORK_LINK)), ls.size.toLong)
    assertEquals(counted(linked.counter(UpstreamDataset.SOURCE_REF_MEMBERSHIP)), ms.size.toLong)
    val man = right(Wire.decode[RunManifest](fileLines(out.resolve(RunOutputs.ManifestFile)).head))
    rep.stageCounts.foreach(c =>
      assertEquals(man.parameters.get(s"count.${c.counter}"), Some(c.value.toString), c.counter)
    )
  }

  // ------------------------------------------------------------------ 2. amplified, accepted

  test("amplified RESEARCHER decisions (> 3 buffers) are accepted: same rows, UNMATCHED + n") {
    val c = amplifiedCopy(SmallN)
    val size = Files.size(c.resolve(s"researcher/$Decisions"))
    assert(size > 3L * Buffer && size > 200000L, s"precondition: only $size bytes")
    val out = exported(c, pinFile(pinText(c)))
    sameRows(out, baseOut, "amplified")
    val base = report(baseOut)
    val amp = report(out)
    val unmatched = UpstreamRefOutcome.UNMATCHED.counter(UpstreamDataset.SOURCE_REF_MEMBERSHIP)
    val want = stageCounts(base).updated(unmatched, stageCounts(base)(unmatched) + SmallN)
    assertEquals(stageCounts(amp), want)
    assertEquals(rejectedDiag(amp), rejectedDiag(base) + SmallN)
    def records(r: ProjectionReport) = r.inputFiles
      .find(f => f.runId == erRunIds("RESEARCHER") && f.path == Decisions)
      .map(_.records)
    assertEquals(records(amp), records(base).map(_ + SmallN))
  }

  // ------------------------------------------------------------------ 2. tamper, fail closed

  test("one byte changed in a MIDDLE decision line of a > 200 KB file is refused") {
    val c = amplifiedCopy(SmallN)
    val run = c.resolve("researcher")
    val file = run.resolve(Decisions)
    val before = Files.readAllBytes(file)
    val shaBefore = fileSha(file)
    val starts = lineStarts(before)
    val mid = starts(starts.size / 2)
    val (_, end) = lineBounds(before, mid)
    val line = new String(before, mid, end - mid, ISO_8859_1) // char offsets are byte offsets
    val k = line.indexOf(PadRule + "01=")
    assert(k >= 0, s"precondition: no padding rule in the middle line: $line")
    val off = mid + k + PadRule.length + 3 + 10
    assert(off > Buffer && off < before.length - Buffer, s"offset $off of ${before.length}")
    val after = before.clone()
    after(off) = if before(off) == '0'.toByte then '1'.toByte else '0'.toByte
    Files.write(file, after)
    // (i) the run report still has the old digest; the pinned list was made from the new bytes
    refusedWith(c, pinFile(pinText(c)), Vector(file.toString, "differs from the run report"))
    // (ii) the run report records the new digest; the pinned list keeps the old one for the file
    reportDigest(run, Decisions)
    val shaAfter = fileSha(file)
    assertNotEquals(shaAfter, shaBefore)
    val pins = pinText(c)
    assert(pins.contains(shaAfter), "precondition: the new digest is pinned")
    refusedWith(
      c,
      pinFile(pins.replace(shaAfter, shaBefore)),
      Vector(file.toString, "differs from the pinned value")
    )
  }

  test("a decision no cluster row names that fails core validation is still refused") {
    val c = copyPair(basePair)
    val run = c.resolve("researcher")
    val joined = fileLines(run.resolve(Members))
      .map(ScholarJson.read[ResearcherClusterMember](_))
      .flatMap(_.joinedBy)
      .toSet
    val ls = fileLines(run.resolve(Decisions))
    val idx = ls.indexWhere { l =>
      val d = right(Wire.decode[MatchDecision](l))
      d.decision == MatchOutcome.REJECTED && !joined(d.decisionId.value)
    }
    assert(idx >= 0, "precondition: an unnamed REJECTED decision")
    val j = ujson.read(ls(idx))
    assert(j.obj.contains("confidence"), s"precondition: no confidence field in ${ls(idx)}")
    j("confidence") = ujson.Num(2.0)
    val bad = ujson.write(j)
    assert(Wire.decode[MatchDecision](bad).isLeft, "precondition: the codec accepts confidence 2")
    Files.write(run.resolve(Decisions), ls.updated(idx, bad).map(_ + "\n").mkString.getBytes(UTF_8))
    reportDigest(run, Decisions)
    refusedWith(
      c,
      pinFile(pinText(c)),
      Vector(erRunIds("RESEARCHER"), s"$Decisions:${idx + 1}: ")
    )
  }

  test("a truncated last line without a newline that is not JSON is refused (large file)") {
    val c = amplifiedCopy(SmallN)
    val run = c.resolve("researcher")
    val file = run.resolve(Decisions)
    val b = Files.readAllBytes(file)
    val total = lineStarts(b).size
    assertEquals(b.last, '\n'.toByte)
    val cut = b.dropRight(1 + 30)
    val last = lineAt(cut, cut.length - 1)
    assert(Try(ujson.read(last)).isFailure, "precondition: the truncated line still parses")
    Files.write(file, cut)
    reportDigest(run, Decisions)
    refusedWith(c, pinFile(pinText(c)), Vector(erRunIds("RESEARCHER"), s"$Decisions:$total: "))
  }

  test("a carriage return inside a middle line is refused although the JSON still parses") {
    val c = amplifiedCopy(SmallN)
    val run = c.resolve("researcher")
    val file = run.resolve(Decisions)
    val b = Files.readAllBytes(file)
    val starts = lineStarts(b)
    val k = starts.size / 2
    val at = starts(k)
    assertEquals(b(at), '{'.toByte, "precondition: a JSON object line")
    val withCr = b.take(at + 1) ++ Array('\r'.toByte) ++ b.drop(at + 1)
    assert(Try(ujson.read(lineAt(withCr, at))).isSuccess, "precondition: CR is JSON whitespace")
    assert(at > Buffer, s"precondition: the line starts at $at")
    Files.write(file, withCr)
    reportDigest(run, Decisions)
    refusedWith(
      c,
      pinFile(pinText(c)),
      Vector(file.toString, s"line ${k + 1} contains a carriage return")
    )
  }

  private def shiftText(k: Int): String = "a" * k

  /** The length k of the first-line shift rule that puts bytes [Buffer - 30, Buffer + 34) inside
    * one padding hex run (so [Buffer - 2, Buffer + 2) is too). Computed, not searched: every byte
    * after synthetic line 0 moves by d1 + (k - 1), d1 the growth of the file with k = 1; the shift
    * moves the latest hex run (after line 0) that starts at or before Buffer - 30 - d1 so that it
    * starts exactly at Buffer - 30.
    */
  private lazy val boundaryShift: Int =
    val prefix = Files.size(basePair.resolve(s"researcher/$Decisions")).toInt
    assert(prefix < Buffer - 8192, s"precondition: the fixture decisions take $prefix bytes")
    def bytesOf(c: Path) = Files.readAllBytes(c.resolve(s"researcher/$Decisions"))
    val b0 = bytesOf(amplifiedCopy(SmallN))
    val b1 = bytesOf(amplifiedCopy(SmallN, shiftText(1)))
    val d1 = b1.length - b0.length
    assert(d1 > 0, s"precondition: the shift rule adds $d1 bytes")
    val line0End = lineBounds(b0, prefix)._2
    val target = Buffer - 30
    val text = new String(b0, ISO_8859_1) // one char per byte: char offsets are byte offsets
    val starts = PadHex.findAllMatchIn(text).map(_.start(1)).toVector
    val g = starts
      .filter(s => s > line0End && s <= target - d1)
      .lastOption
      .getOrElse(fail("precondition: no padding hex run before the 64 KiB boundary"))
    val k = target - g - d1 + 1
    assert(k >= 1 && k < 100000, s"precondition: shift length $k")
    k

  /** A boundary copy whose bytes [Buffer - 2, Buffer + 2) are replaced by `seq`. */
  private def splitAtBoundary(seq: Array[Byte]): (Path, Path, String) =
    val c = amplifiedCopy(SmallN, shiftText(boundaryShift))
    val run = c.resolve("researcher")
    val file = run.resolve(Decisions)
    val b = Files.readAllBytes(file)
    assert(insidePad(b, Buffer - 2, Buffer + 2), "precondition: the layout is deterministic")
    System.arraycopy(seq, 0, b, Buffer - 2, 4)
    Files.write(file, b)
    reportDigest(run, Decisions)
    (c, file, lineAt(b, Buffer - 2))

  test("a 4-byte UTF-8 sequence split exactly at the 64 KiB read boundary is accepted") {
    val crab = "🦀".getBytes(UTF_8)
    assertEquals(crab.length, 4)
    val (c, _, line) = splitAtBoundary(crab)
    assert(line.contains("🦀"), "precondition: the boundary line holds the character")
    Wire.decode[MatchDecision](line) match
      case Right(_) => ()
      case Left(fs) => fail(s"precondition: the core codec refuses a non-ASCII rule: $fs")
    val out = exported(c, pinFile(pinText(c)))
    sameRows(out, baseOut, "boundary character")
  }

  test("an invalid continuation byte right after the 64 KiB read boundary is refused") {
    // F0 9F before the boundary, then 'A' 'A': the sequence is malformed at the boundary
    val seq = Array(0xf0.toByte, 0x9f.toByte, 'A'.toByte, 'A'.toByte)
    val (c, file, _) = splitAtBoundary(seq)
    val fs = refusedWith(c, pinFile(pinText(c)), Vector(file.toString, "not valid UTF-8"))
    assert(!fs.exists(_.contains("carriage return")), fs.mkString("\n"))
  }

  // ------------------------------------------------------------------ 2. symlinked pair directory

  test("a pair directory of absolute symlinks is accepted; outputs equal a real copy's") {
    val links = Files.createTempDirectory("et-c12-links")
    runsOf(basePair).foreach { (name, dir) =>
      Files.createSymbolicLink(links.resolve(name), dir.toAbsolutePath.normalize)
      assert(Files.isSymbolicLink(links.resolve(name)), s"precondition: $name is a symlink")
    }
    val linkPins = pinTextOf(runsOf(basePair))
    val copy = copyPair(basePair)
    val copyPins = pinText(copy)
    assertEquals(linkPins, copyPins, "precondition: the same pinned list")
    val viaLinks = exported(links, pinFile(linkPins))
    val viaCopy = exported(copy, pinFile(copyPins))
    assertEquals(tree(viaLinks), tree(viaCopy))
    tree(viaCopy).foreach { n =>
      val a = Files.readAllBytes(viaLinks.resolve(n))
      val b = Files.readAllBytes(viaCopy.resolve(n))
      assert(Arrays.equals(a, b), s"$n differs between the symlinked pair and the real copy")
    }
    sameRows(viaLinks, baseOut, "symlinked pair")
  }

  // ------------------------------------------------------------------ 3. opt-in large fixture

  test("opt-in: generate an amplified projection input pair (scholarchain.er.c12.largeOut)") {
    val prop = sys.props.get(LargeOutProperty)
    assume(prop.isDefined, s"set -D$LargeOutProperty=<a path that does not exist yet>")
    val root = Paths.get(prop.get).toAbsolutePath.normalize
    assume(
      !Files.exists(root, LinkOption.NOFOLLOW_LINKS),
      s"$root already exists; give a path that does not exist yet"
    )
    val n = sys.props.get(LargeNProperty).map(_.trim.toInt).getOrElse(600000)
    assert(n > 0 && n < 100000000, s"-D$LargeNProperty=$n is out of range")
    Files.createDirectories(root)
    val inputs = inputRunsBelow(root.resolve("inputs"))
    val baseDir = root.resolve("base")
    val base = writeErPair(baseDir.resolve("pair"), inputs)
    val basePins = baseDir.resolve("pinned.sha256")
    Files.write(basePins, pinText(base).getBytes(UTF_8), StandardOpenOption.CREATE_NEW)
    val baseProjection = exportTo(base, basePins, baseDir.resolve("projection"))

    val pair = root.resolve("pair")
    runsOf(base).foreach((name, dir) => copyTree(dir, pair.resolve(name)))
    val researcher = pair.resolve("researcher")
    val gen = synthFor(templateOf(researcher), TargetLineBytes)
    val clusterText = Vector(Members, Canonical).map(f => fileLines(researcher.resolve(f)))
    assert(
      !clusterText.flatten.exists(l => l.contains("conf/c12syn/") || l.contains("openalex:W97")),
      "precondition: a synthetic endpoint already appears in a cluster row"
    )
    // the codec round trip of the first and the last synthetic decision
    assertEquals(right(Wire.decode[MatchDecision](gen.line(0))), gen.decision(0))
    assertEquals(right(Wire.decode[MatchDecision](gen.line(n - 1))), gen.decision(n - 1))
    amplify(researcher, n, gen)
    val pins = root.resolve("pinned.sha256")
    Files.write(pins, pinText(pair).getBytes(UTF_8), StandardOpenOption.CREATE_NEW)

    val decisionsFile = researcher.resolve(Decisions)
    val rejectedFile = researcher.resolve(Rejected)
    val baseDecisions = base.resolve(s"researcher/$Decisions")
    val baseReport = report(baseProjection)
    val unmatched = UpstreamRefOutcome.UNMATCHED.counter(UpstreamDataset.SOURCE_REF_MEMBERSHIP)
    val baseUnmatched = stageCounts(baseReport)(unmatched)
    val baseDiag = rejectedDiag(baseReport)
    val diagName = RejectedKey.mkString(" ")
    val sizes = Vector(decisionsFile, rejectedFile, baseDecisions).map(Files.size(_))
    val readme = Vector(
      "c12 large projection input pair (test-engineer, HA30; ProjectionReadingAdversarialSuite)",
      s"generated with -D$LargeOutProperty=$root -D$LargeNProperty=$n",
      "",
      "inputs/                 source and blocking fixture runs (synthetic ErKit records)",
      s"base/pair/researcher    ER RESEARCHER run ${erRunIds("RESEARCHER")} (RunResolution)",
      s"base/pair/work          ER WORK run ${erRunIds("WORK")} (same parents, " +
        s"inputSetDigest and code revision $codeRevision)",
      "base/pinned.sha256      sha256sum of base/pair (paths relative to base/pair)",
      s"base/projection/        ExportCoreLinks of base/pair (run $projRun)",
      "pair/researcher         base researcher run, AMPLIFIED (see below)",
      "pair/work               base work run, unchanged copy",
      "pinned.sha256           sha256sum of pair (paths relative to pair)",
      "",
      s"amplification: $n synthetic REJECTED decisions appended to the RESEARCHER datasets",
      s"  $Decisions and $Rejected (the outcome table stays the complete table filtered).",
      "  Each is a core MatchDecision validated by the core codec, ID = MatchDecisionId.of(a, b, " +
        s"${gen.template.policyVersion}, ${gen.template.runId.value}),",
      "  the template decision's policy version, provenance (supportRef = the synthetic pair ID),",
      s"  features and reason codes, ${gen.padRules} padding rules '$PadRule<NN>=<64 hex>',",
      "  endpoints mention:dblp:conf/c12syn/S<i>#1 x source-author:openalex:W97<i>#1, which",
      "  appear in no cluster row.",
      "  run-report.json: both outputs' sha256 and records, decisions [REJECTED, <path>] and the",
      "  template reasonCodes counts updated; candidates, llm and reviewQueue counts unchanged.",
      "  The run manifest lists no output digest and is unchanged.",
      "",
      s"sizes: $decisionsFile ${sizes(0)} bytes (base ${sizes(2)} bytes)",
      s"       $rejectedFile ${sizes(1)} bytes",
      "",
      "expected effect of projecting pair/ (ExportCoreLinks",
      "  --researcher-run <root>/pair/researcher --work-run <root>/pair/work",
      "  --pinned-sha256 <root>/pinned.sha256 --out <new dir> ...):",
      "  - work-link and source-ref-membership part files byte-identical to base/projection;",
      s"  - stage count $unmatched = $baseUnmatched + $n = ${baseUnmatched + n};" +
        " every other stage count unchanged;",
      s"  - diagnostic $diagName = $baseDiag + $n = ${baseDiag + n};",
      s"  - inputFiles records of ${erRunIds("RESEARCHER")}/$Decisions grow by $n."
    ).mkString("", "\n", "\n")
    Files.write(root.resolve("README.txt"), readme.getBytes(UTF_8), StandardOpenOption.CREATE_NEW)
    println(s"c12 large fixture: root $root, N = $n")
    println(s"c12 large fixture: amplified pair $pair, pinned list $pins")
    println(s"c12 large fixture: base pair $base, pinned list $basePins")
    println(s"c12 large fixture: base projection $baseProjection")
    println(s"c12 large fixture: $decisionsFile ${sizes(0)} bytes")
    println(s"c12 large fixture: $rejectedFile ${sizes(1)} bytes")
    println(s"c12 large fixture: base decisions $baseDecisions ${sizes(2)} bytes")
    println(
      s"c12 large fixture: expected $unmatched ${baseUnmatched + n}, " +
        s"$diagName ${baseDiag + n}; rows identical to the base projection"
    )
    println(s"c12 large fixture: README ${root.resolve("README.txt")}")
  }
