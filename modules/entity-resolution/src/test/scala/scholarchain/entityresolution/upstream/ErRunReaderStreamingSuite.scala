package scholarchain.entityresolution.upstream

import java.nio.charset.StandardCharsets.UTF_8
import java.nio.file.{Files, Path, Paths}

import scala.jdk.CollectionConverters.*

import scholarchain.core.blocking.CandidateEntityKind
import scholarchain.core.id.{Hashing, MatchDecisionId, StableRef}
import scholarchain.core.json.Wire
import scholarchain.core.model.MatchDecision
import scholarchain.entityresolution.resolve.{CodeIdentity, ResearcherClusterMember, RunOutputs}
import scholarchain.entityresolution.resolve.RunResolution
import scholarchain.entityresolution.review.ReviewFixtures
import scholarchain.entityresolution.review.ReviewFixtures.right

/** HA30: the streaming ER-input reading of the upstream projection against the whole-file reading
  * it replaces ([[LegacyErRunReader]], a verbatim test copy of the checkpoint 062e0022 reader), on
  * real ER runs (RunResolution on the review fixtures): the same verified run, exactly the same
  * findings in the same order for malformed, truncated, tampered or incomplete inputs, and
  * byte-identical projection outputs. Every refusal writes nothing.
  */
class ErRunReaderStreamingSuite extends munit.FunSuite:
  private val sha = "0123456789abcdef0123456789abcdef01234567"
  private val at = "2026-11-08T12:00:00Z"
  private val projRun = "run-66666666-6666-4666-8666-666666666666"
  private val R = CandidateEntityKind.RESEARCHER
  private val W = CandidateEntityKind.WORK
  private val Decisions = "match-decision/part-00000.jsonl"
  private val Violations = "cluster-violation/part-00000.jsonl"
  private val Canonical = "canonical-researcher/part-00000.jsonl"
  private val Members = "researcher-cluster-member/part-00000.jsonl"
  private val Clusters = "work-cluster/part-00000.jsonl"

  private def policyFile(name: String): Path =
    Vector(Paths.get("modules/entity-resolution/policy", name), Paths.get("policy", name))
      .find(Files.isRegularFile(_))
      .getOrElse(fail(s"policy file $name not found"))

  private lazy val inputRuns: Vector[Path] =
    ReviewFixtures.writeRuns(Files.createTempDirectory("er-stream-inputs"))

  /** One ER researcher run and one ER work run below a fresh common parent. */
  private def erRuns(runR: String, runW: String): Path =
    val parent = Files.createTempDirectory("er-stream-runs")
    def args(kind: String, conf: String, out: Path, run: String) =
      Vector(
        "--kind",
        kind,
        "--config",
        policyFile(conf).toString,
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
      ) ++ inputRuns.map(_.toString)
    right(
      RunResolution.run(
        args(
          "RESEARCHER",
          "er-resolution-v1.p0r12.researcher.conf",
          parent.resolve("researcher"),
          runR
        )
      )
    )
    right(
      RunResolution.run(
        args("WORK", "er-resolution-v1.p0r12.work.conf", parent.resolve("work"), runW)
      )
    )
    parent

  private def regularFiles(dir: Path): Vector[Path] =
    val s = Files.walk(dir)
    try s.iterator().asScala.filter(Files.isRegularFile(_)).toVector.sortBy(_.toString)
    finally s.close()

  /** `sha256sum` lines of every file below `parent` (paths `./researcher/...`). */
  private def pinText(parent: Path): String =
    regularFiles(parent)
      .map(p => s"${Hashing.sha256Hex(Files.readAllBytes(p))}  ./${parent.relativize(p)}\n")
      .mkString

  private def pinFile(text: String): Path =
    val f = Files.createTempDirectory("er-stream-pin").resolve("pinned.sha256")
    Files.write(f, text.getBytes(UTF_8))
    f

  private def pin(parent: Path): Path = pinFile(pinText(parent))

  private def exportArgs(parent: Path, pinned: Path, out: Path) =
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
      sha,
      "--tree-state",
      "dirty",
      "--candidate-inventory",
      "c12-ha30-test",
      "--run-id",
      projRun,
      "--created-at",
      at
    )

  private def newOut(): Path = Files.createTempDirectory("er-stream-out").resolve("out")

  private lazy val runs1: Path =
    erRuns("run-44444444-4444-4444-8444-444444444444", "run-55555555-5555-4555-8555-555555555555")
  private lazy val pinned1: Path = pin(runs1)

  /** A writable copy of the ER runs below a new parent (files copied one by one). */
  private def copyRuns(src: Path): Path =
    val dst = Files.createTempDirectory("er-stream-copy")
    regularFiles(src).foreach { p =>
      val t = dst.resolve(src.relativize(p).toString)
      Files.createDirectories(t.getParent)
      Files.write(t, Files.readAllBytes(p))
    }
    dst

  /** Replaces the bytes of one file of a copied run (`name` relative to the run directory). Unless
    * `report` is false, the run report records the new digest and, when given, `records`.
    */
  private def mutate(
      parent: Path,
      run: String,
      name: String,
      records: Option[Long] = None,
      report: Boolean = true
  )(f: Array[Byte] => Array[Byte]): Unit =
    val p = parent.resolve(s"$run/$name")
    val b = f(Files.readAllBytes(p))
    Files.write(p, b)
    if report then
      val rp = parent.resolve(s"$run/${RunOutputs.ReportFile}")
      val rep = ujson.read(new String(Files.readAllBytes(rp), UTF_8))
      rep("outputs").arr.foreach { o =>
        if o("name").str == name then
          o("sha256") = ujson.Str(Hashing.sha256Hex(b))
          records.foreach(n => o("records") = ujson.Num(n.toDouble))
      }
      Files.write(rp, (ujson.write(rep, indent = 2) + "\n").getBytes(UTF_8))

  private def textLines(b: Array[Byte]): Vector[String] =
    new String(b, UTF_8).split("\n").toVector

  /** Replaces line `i` (0-based) of a newline-terminated JSON Lines file. */
  private def line(i: Int)(g: String => String)(b: Array[Byte]): Array[Byte] =
    val ls = textLines(b)
    assert(ls.size > i, s"the fixture file has ${ls.size} lines")
    ls.updated(i, g(ls(i))).map(_ + "\n").mkString.getBytes(UTF_8)

  private def lineCount(parent: Path, run: String, name: String): Int =
    textLines(Files.readAllBytes(parent.resolve(s"$run/$name"))).size

  private def joinedBy(r: LegacyRun): Set[String] =
    (r.workClusters.flatMap(_.members.flatMap(_.joinedBy)) ++ r.members.flatMap(_.joinedBy)).toSet

  private def assertEquivalent(now: ErRun, before: LegacyRun): Unit =
    assertEquals(now.files, before.files)
    assertEquals(now.dir, before.dir)
    assertEquals(now.manifest, before.manifest)
    assertEquals(now.manifestSha256, before.manifestSha256)
    assertEquals(now.reportSha256, before.reportSha256)
    assertEquals(now.policyVersion, before.policyVersion)
    assertEquals(now.decisions, before.decisions.map(DecisionFacts.of))
    assertEquals(now.violations, before.violations)
    assertEquals(now.workClusters, before.workClusters)
    assertEquals(now.canonical, before.canonical)
    assertEquals(now.members, before.members)
    val names = joinedBy(before)
    assertEquals(
      now.joined,
      before.decisions
        .filter(d => names(d.decisionId.value))
        .map(d => d.decisionId.value -> d)
        .toMap
    )

  /** Both readers on both runs: exactly the same findings in the same order, or equivalent runs.
    * Returns the streaming reader's findings.
    */
  private def compareReaders(parent: Path, pinned: Path): Vector[String] =
    val ps = right(PinnedChecksums.load(pinned, parent))
    Vector(R -> "researcher", W -> "work").flatMap { (kind, sub) =>
      val dir = parent.resolve(sub)
      (ErRunReader.read(dir, kind, ps), LegacyErRunReader.read(dir, kind, ps)) match
        case (Left(now), Left(before)) =>
          assertEquals(now, before)
          now
        case (Right(now), Right(before)) =>
          assertEquivalent(now, before)
          Vector.empty
        case (now, before) =>
          fail(s"$kind: streaming accepted=${now.isRight}, whole-file accepted=${before.isRight}")
    }

  /** The projection outputs (manifest, both datasets, report) are byte-identical to the outputs
    * built from the whole-file reading, every decision available by ID as before HA30.
    */
  private def sameOutputs(parent: Path, pinned: Path): Unit =
    val out = newOut()
    val a = right(ExportCoreLinks.parseArgs(exportArgs(parent, pinned, out)))
    val code = right(CodeIdentity.current(sha, "dirty"))
    val (files, _, _) = right(ExportCoreLinks.project(a, code))
    val ps = right(PinnedChecksums.load(pinned, parent))
    val r = right(LegacyErRunReader.read(a.researcherRun, R, ps)).asErRun
    val w = right(LegacyErRunReader.read(a.workRun, W, ps)).asErRun
    val runId = a.runId.getOrElse(fail("no run ID"))
    val createdAt = a.createdAt.getOrElse(fail("no creation time"))
    val wl = right(Projection.works(w, runId))
    val sm = right(Projection.researchers(r, runId))
    val (reference, _, _) =
      right(ExportCoreLinks.assemble(a, code, ps, r, w, runId, createdAt, wl, sm))
    assertEquals(files.map(_._1), reference.map(_._1))
    files.zip(reference).foreach { case ((name, b), (_, rb)) =>
      assert(java.util.Arrays.equals(b, rb), s"$name differs from the whole-file reference")
    }
    assert(wl.rows.nonEmpty && sm.rows.nonEmpty, "the fixture yields rows")
    assert(!Files.exists(out), "project writes nothing")

  /** Both readers refuse with the same findings; the entry point refuses too and writes nothing.
    */
  private def refused(parent: Path, pinned: Path, expect: String): Vector[String] =
    val findings = compareReaders(parent, pinned)
    assert(findings.exists(_.contains(expect)), findings.mkString("\n"))
    val o = newOut()
    ExportCoreLinks.run(exportArgs(parent, pinned, o)) match
      case Right(_)   => fail(s"expected a refusal containing '$expect'")
      case Left(errs) => assert(errs.exists(_.contains(expect)), errs.mkString("\n"))
    assert(!Files.exists(o), "nothing is written on a refusal")
    findings

  // ------------------------------------------------------------------ equivalence

  test("real ER runs: the same verified runs and byte-identical projection outputs") {
    assertEquals(compareReaders(runs1, pinned1), Vector.empty)
    sameOutputs(runs1, pinned1)
  }

  private def keptRelationship(run: ErRun): Unit =
    val named =
      (run.workClusters.flatMap(_.members.flatMap(_.joinedBy)) ++
        run.members.flatMap(_.joinedBy)).toSet
    assert(run.joined.nonEmpty)
    assertEquals(run.joined.keySet, named.intersect(run.decisions.map(_.decisionId.value).toSet))
    run.joined.foreach((k, d) => assertEquals(d.decisionId.value, k))
    assertEquals(
      run.decisions.map(_.decisionId.value).toSet.size,
      run.decisions.size,
      "unique decision IDs"
    )

  test("only joinedBy decisions are kept in full; every decision is kept as facts") {
    val ps = right(PinnedChecksums.load(pinned1, runs1))
    Vector(R -> "researcher", W -> "work").foreach { (kind, sub) =>
      keptRelationship(right(ErRunReader.read(runs1.resolve(sub), kind, ps)))
    }
    // every decision of the fixture is some cluster row's joinedBy, so a run with a decision
    // that no row names is constructed: a valid copy of the first researcher decision with a
    // fresh target endpoint and its formula decision ID
    val c = copyRuns(runs1)
    val path = c.resolve(s"researcher/$Decisions")
    val first = right(Wire.decode[MatchDecision](textLines(Files.readAllBytes(path)).head))
    val fresh = right(StableRef.parse("source-author:openalex:W1999999999#1"))
    val extra = first.copy(
      decisionId = MatchDecisionId.of(first.sourceId, fresh, first.policyVersion, first.runId),
      targetId = fresh
    )
    val n = lineCount(c, "researcher", Decisions)
    mutate(c, "researcher", Decisions, records = Some(n + 1L))(b =>
      b ++ (right(Wire.encode(extra)) + "\n").getBytes(UTF_8)
    )
    val p = pin(c)
    assertEquals(compareReaders(c, p), Vector.empty)
    val r = right(ErRunReader.read(c.resolve("researcher"), R, right(PinnedChecksums.load(p, c))))
    keptRelationship(r)
    assert(r.decisions.exists(_.decisionId == extra.decisionId), "the extra decision is a fact")
    assert(!r.joined.contains(extra.decisionId.value), "no row names the extra decision")
    assert(r.joined.size < r.decisions.size, "a decision no row names is not kept in full")
  }

  test("a final newline missing is accepted: the same runs and byte-identical outputs") {
    val c = copyRuns(runs1)
    Vector("researcher" -> Decisions, "researcher" -> Members, "work" -> Clusters).foreach {
      (run, name) =>
        mutate(c, run, name) { b =>
          assertEquals(b.last, '\n'.toByte)
          b.dropRight(1)
        }
    }
    val p = pin(c)
    assertEquals(compareReaders(c, p), Vector.empty)
    sameOutputs(c, p)
  }

  test("an empty dataset file and a file that is exactly one newline have no lines") {
    val c = copyRuns(runs1)
    mutate(c, "researcher", Violations, records = Some(0L))(_ => Array.emptyByteArray)
    mutate(c, "work", Violations, records = Some(0L))(_ => "\n".getBytes(UTF_8))
    assertEquals(compareReaders(c, pin(c)), Vector.empty)
  }

  // ------------------------------------------------------------------ fail closed, same findings

  test("a truncated record is refused with the same finding") {
    val c = copyRuns(runs1)
    val n = lineCount(c, "researcher", Decisions)
    mutate(c, "researcher", Decisions)(_.dropRight(40))
    refused(c, pin(c), s"$Decisions:$n: ")
  }

  test("malformed records (core codec and module reader) are refused with the same findings") {
    val c = copyRuns(runs1)
    mutate(c, "work", Decisions)(line(1)(_ => """{"schemaVersion":"match-decision-v1"}"""))
    mutate(c, "researcher", Members)(line(0)(_ => """{"x":1}"""))
    // the entry point stops at the first run that fails (researcher); compareReaders inside
    // refused checks both runs against the whole-file reader
    val fs = refused(c, pin(c), s"$Members:1: unreadable")
    assert(fs.exists(_.contains(s"$Decisions:2: ")), fs.mkString("\n"))
  }

  test("invalid UTF-8 is refused with the same finding; it wins over a line error") {
    val c = copyRuns(runs1)
    mutate(c, "researcher", Canonical)(b => b.take(10) ++ Array(0xff.toByte) ++ b.drop(10))
    // an empty first line, and a truncated two-byte sequence at the very end
    mutate(c, "work", Clusters)(b => "\n".getBytes(UTF_8) ++ b ++ Array(0xc3.toByte))
    val fs = refused(c, pin(c), "not valid UTF-8")
    assert(fs.exists(f => f.contains(Clusters) && f.contains("not valid UTF-8")), fs.mkString)
    assert(!fs.exists(_.contains("is empty")), fs.mkString("\n"))
  }

  test("an empty line and a carriage return are refused with the same findings") {
    val c = copyRuns(runs1)
    mutate(c, "researcher", Decisions)(line(1)(l => l + "\n"))
    mutate(c, "work", Decisions)(line(0)(l => l + "\r"))
    val fs = refused(c, pin(c), "line 3 is empty")
    assert(fs.exists(_.contains("line 1 contains a carriage return")), fs.mkString("\n"))
  }

  test("a digest that differs from the run report is refused") {
    val c = copyRuns(runs1)
    mutate(c, "researcher", Decisions, report = false)(b => b ++ b.takeRight(1))
    refused(c, pin(c), "SHA-256 differs from the run report")
  }

  test("a digest that differs from the pinned list, or a file it does not list, is refused") {
    val c = copyRuns(runs1)
    val before = Hashing.sha256Hex(Files.readAllBytes(c.resolve(s"work/$Clusters")))
    // the run report is updated consistently; only the pinned list disagrees
    mutate(c, "work", Clusters)(line(0)(l => l + " "))
    val after = Hashing.sha256Hex(Files.readAllBytes(c.resolve(s"work/$Clusters")))
    assertNotEquals(before, after)
    refused(c, pinFile(pinText(c).replace(after, before)), "differs from the pinned value")
    val unlisted = pinText(c).linesIterator.filterNot(_.endsWith(s"work/$Clusters")).mkString("\n")
    refused(c, pinFile(unlisted + "\n"), "is not listed in the pinned checksums")
  }

  test("a line count that differs from the run report is refused") {
    val c = copyRuns(runs1)
    val n = lineCount(c, "researcher", Canonical)
    mutate(c, "researcher", Canonical, records = Some(n + 1L))(identity)
    refused(c, pin(c), s"$n lines, the run report says ${n + 1}")
  }

  test("unlisted, missing files and a missing dataset directory are refused") {
    val c = copyRuns(runs1)
    val extra = c.resolve("researcher/match-decision/part-00001.jsonl")
    Files.write(extra, Files.readAllBytes(c.resolve(s"researcher/$Decisions")))
    Files.delete(c.resolve(s"researcher/$Members"))
    Files.delete(c.resolve(s"work/$Clusters"))
    Files.delete(c.resolve("work/work-cluster"))
    val fs = refused(c, pin(c), "unlisted files match-decision/part-00001.jsonl")
    assert(fs.exists(_.endsWith(s"$Members: missing")), fs.mkString("\n"))
    assert(fs.exists(_.contains("dataset directory missing")), fs.mkString("\n"))
  }

  test("an incomplete run (no run-report.json, the temporary report present) is refused") {
    val c = copyRuns(runs1)
    val report = c.resolve(s"researcher/${RunOutputs.ReportFile}")
    Files.move(report, c.resolve(s"researcher/${RunOutputs.ReportTemp}"))
    refused(c, pin(c), s"$report: missing")
  }

  test("findings of several datasets keep the fixed dataset order (cluster rows read first)") {
    val c = copyRuns(runs1)
    mutate(c, "researcher", Decisions)(line(0)(_ => "{}"))
    mutate(c, "researcher", Canonical, report = false)(b => b ++ b.takeRight(1))
    mutate(c, "researcher", Members)(line(0)(_ => "[]"))
    mutate(c, "work", Decisions)(line(0)(_ => "{}"))
    mutate(c, "work", Clusters)(line(0)(_ => "[]"))
    val fs = refused(c, pin(c), s"$Decisions:1: ")
    def first(s: String): Int = fs.indexWhere(_.contains(s))
    val researcher = fs.takeWhile(!_.contains("run-5555"))
    assert(researcher.nonEmpty, fs.mkString("\n"))
    assert(first(Decisions) < first(Canonical), fs.mkString("\n"))
    assert(first(Canonical) < first(Members), fs.mkString("\n"))
    val work = fs.drop(researcher.size)
    assert(
      work.indexWhere(_.contains(Decisions)) < work.indexWhere(_.contains(Clusters)),
      fs.mkString("\n")
    )
  }

  // ------------------------------------------------------------------ tentative per-file results
  //
  // A file's lines are decoded and checked while it is scanned, before its digest, UTF-8, line
  // and count verdict is known. The tests below put lines that fail decoding (a decision) and row
  // checks (a member row of another policy and schema) BEFORE a file-level failure in the same
  // file. The whole-file reader never decodes such a file, so it reports only the file finding.
  // A deliberately buggy variant of ErRunReader.stream that commits fileDecodeErrors,
  // fileRowErrors or fileKept also on Left (e.g. moving the three `++=` lines out of
  // `case Right(s)`) reports the early findings (or, through fileKept, a duplicate decision ID)
  // and fails these tests: compareReaders asserts the exact finding vector of LegacyErRunReader,
  // and the early markers are asserted absent. The control test shows the same bad lines are
  // reported when the file passes.

  private val BadSchema = "er-researcher-cluster-member-v9"

  /** Line 1 of the member file: another policy (row finding) and another schema (row finding). */
  private def badMember(l: String): String =
    val key = "\"policyVersion\":\""
    val i = l.indexOf(key) // the row's own policy (it precedes the provenance object)
    assert(i >= 0 && i < l.indexOf("\"provenance\""), l)
    l.patch(i + key.length, "x-", 0)
      .replace(s"\"${ResearcherClusterMember.Schema}\"", s"\"$BadSchema\"")

  private val badLines: Vector[(String, Array[Byte] => Array[Byte])] = Vector(
    Decisions -> line(0)(_ => "{}"),
    Members -> line(0)(badMember)
  )

  /** Findings that only the early bad lines (or committed records of a failing file) produce. */
  private val EarlyMarkers =
    Vector(s"$Decisions:1: ", "policy x-", s"schema $BadSchema", ": duplicate ")

  private def onlyFileFindings(expect: String)(setup: Path => Path): Unit =
    val c = copyRuns(runs1)
    val fs = refused(c, setup(c), expect)
    assertEquals(fs.count(_.contains(expect)), 2, fs.mkString("\n"))
    EarlyMarkers.foreach(m => assert(!fs.exists(_.contains(m)), s"$m in\n${fs.mkString("\n")}"))

  /** Bad lines, then `late` on the same file; the run report records the result. */
  private def badThen(c: Path, late: Array[Byte] => Array[Byte]): Path =
    badLines.foreach((name, bad) => mutate(c, "researcher", name)(bad.andThen(late)))
    pin(c)

  test("control: the early bad lines are reported by both readers when their files pass") {
    val c = copyRuns(runs1)
    val fs = refused(c, badThen(c, identity), s"$Decisions:1: ")
    EarlyMarkers
      .filterNot(_ == ": duplicate ")
      .foreach(m => assert(fs.exists(_.contains(m)), s"$m missing in\n${fs.mkString("\n")}"))
  }

  test("bad lines, then a digest that differs from the run report: only the file finding") {
    onlyFileFindings("SHA-256 differs from the run report") { c =>
      badLines.foreach((name, bad) => mutate(c, "researcher", name, report = false)(bad))
      pin(c)
    }
  }

  test("bad lines, then a digest that differs from the pinned list: only the file finding") {
    onlyFileFindings("differs from the pinned value") { c =>
      def digest(name: String) =
        Hashing.sha256Hex(Files.readAllBytes(c.resolve(s"researcher/$name")))
      val before = badLines.map((name, _) => digest(name))
      badLines.foreach((name, bad) => mutate(c, "researcher", name)(bad))
      val after = badLines.map((name, _) => digest(name))
      pinFile(after.zip(before).foldLeft(pinText(c))((t, ab) => t.replace(ab._1, ab._2)))
    }
  }

  test("bad lines, then invalid UTF-8 at the end: only the file finding") {
    onlyFileFindings("not valid UTF-8")(c => badThen(c, b => b ++ Array(0xff.toByte)))
  }

  test("bad lines, then an empty last line: only the file finding") {
    onlyFileFindings("is empty")(c => badThen(c, b => b ++ "\n".getBytes(UTF_8)))
  }

  test("bad lines, then a carriage return in the last line: only the file finding") {
    onlyFileFindings("contains a carriage return") { c =>
      badThen(c, b => line(textLines(b).size - 1)(_ + "\r")(b))
    }
  }

  test("bad lines, then a line count that differs from the run report: only the file finding") {
    onlyFileFindings("the run report says") { c =>
      badLines.foreach { (name, bad) =>
        val n = lineCount(c, "researcher", name)
        mutate(c, "researcher", name, records = Some(n + 1L))(bad)
      }
      pin(c)
    }
  }

  /** Adds `name` with `b` to a copied run and lists it in the run report with `records`. */
  private def listFile(parent: Path, run: String, name: String, b: Array[Byte], records: Long) =
    Files.write(parent.resolve(s"$run/$name"), b)
    val rp = parent.resolve(s"$run/${RunOutputs.ReportFile}")
    val rep = ujson.read(new String(Files.readAllBytes(rp), UTF_8))
    rep("outputs").arr += ujson.Obj(
      "name" -> ujson.Str(name),
      "sha256" -> ujson.Str(Hashing.sha256Hex(b)),
      "records" -> ujson.Num(records.toDouble)
    )
    Files.write(rp, (ujson.write(rep, indent = 2) + "\n").getBytes(UTF_8))

  test("a failing file that repeats the decision IDs of a passing file adds no duplicate") {
    val second = "match-decision/part-00001.jsonl"
    def withSecond(records: Long => Long): (Path, Long) =
      val c = copyRuns(runs1)
      val b = Files.readAllBytes(c.resolve(s"researcher/$Decisions"))
      val n = textLines(b).size.toLong
      listFile(c, "researcher", second, b, records(n))
      (c, n)
    val (c, n) = withSecond(_ + 1)
    val fs = refused(c, pin(c), s"$second: $n lines, the run report says ${n + 1}")
    assert(!fs.exists(_.contains(": duplicate ")), fs.mkString("\n"))
    // control: when the second file passes, its decision IDs are reported as duplicates
    val (d, _) = withSecond(identity)
    refused(d, pin(d), ": duplicate ")
  }
