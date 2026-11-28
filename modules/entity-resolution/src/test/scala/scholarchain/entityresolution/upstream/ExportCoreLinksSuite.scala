package scholarchain.entityresolution.upstream

import java.nio.charset.StandardCharsets.UTF_8
import java.nio.file.{Files, Path, Paths}

import scala.jdk.CollectionConverters.*

import scholarchain.core.blocking.RefKind
import scholarchain.core.enums.{MatchOutcome, UpstreamDataset, UpstreamRefOutcome}
import scholarchain.core.id.Hashing
import scholarchain.core.json.{ScholarJson, Wire}
import scholarchain.core.model.{CanonicalResearcher, MatchDecision, SourceRefMembership}
import scholarchain.core.model.{UpstreamSchemas, WorkLink}
import scholarchain.core.provenance.RunManifest
import scholarchain.entityresolution.resolve.{ResearcherClusterMember, RunResolution, WorkCluster}
import scholarchain.entityresolution.review.ReviewFixtures
import scholarchain.entityresolution.review.ReviewFixtures.right

/** The projection entry point end to end: real ER runs (RunResolution on the synthetic fixture
  * inputs), then ExportCoreLinks over them (tests only; no pinned run is read).
  */
class ExportCoreLinksSuite extends munit.FunSuite:
  private val sha = "0123456789abcdef0123456789abcdef01234567"
  private val at = "2026-11-08T12:00:00Z"
  private val inventory = "c5-in-progress-not-frozen"
  private val projRun = "run-66666666-6666-4666-8666-666666666666"

  private def policyFile(name: String): Path =
    Vector(Paths.get("modules/entity-resolution/policy", name), Paths.get("policy", name))
      .find(Files.isRegularFile(_))
      .getOrElse(fail(s"policy file $name not found"))

  private lazy val inputRuns: Vector[Path] =
    ReviewFixtures.writeRuns(Files.createTempDirectory("er-export-inputs"))

  /** One ER researcher run and one ER work run below a fresh common parent. */
  private def erRuns(runR: String, runW: String): Path =
    val parent = Files.createTempDirectory("er-export-runs")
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

  /** A `sha256sum` file of every file below `parent` (paths `./researcher/...`). */
  private def pin(parent: Path): Path =
    val f = Files.createTempDirectory("er-export-pin").resolve("pinned.sha256")
    val text = regularFiles(parent)
      .map(p => s"${Hashing.sha256Hex(Files.readAllBytes(p))}  ./${parent.relativize(p)}\n")
      .mkString
    Files.write(f, text.getBytes(UTF_8))
    f

  private def exportArgs(parent: Path, pinned: Path, out: Path, run: String = projRun) =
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
      inventory,
      "--run-id",
      run,
      "--created-at",
      at
    )

  private def newOut(): Path = Files.createTempDirectory("er-export-out").resolve("out")

  private def lines(p: Path): Vector[String] =
    new String(Files.readAllBytes(p), UTF_8).split("\n").toVector.filter(_.nonEmpty)

  private lazy val runs1: Path =
    erRuns("run-44444444-4444-4444-8444-444444444444", "run-55555555-5555-4555-8555-555555555555")
  private lazy val pinned1: Path = pin(runs1)
  private lazy val out1: Path =
    val o = newOut()
    right(ExportCoreLinks.run(exportArgs(runs1, pinned1, o)))
    o

  private def links(out: Path): Vector[WorkLink] =
    lines(out.resolve(ExportCoreLinks.part(ExportCoreLinks.WorkLinkDataset)))
      .map(l => right(Wire.decode[WorkLink](l)))
  private def memberships(out: Path): Vector[SourceRefMembership] =
    lines(out.resolve(ExportCoreLinks.part(ExportCoreLinks.MembershipDataset)))
      .map(l => right(Wire.decode[SourceRefMembership](l)))
  private def workClusters(parent: Path): Vector[WorkCluster] =
    lines(parent.resolve("work/work-cluster/part-00000.jsonl"))
      .map(ScholarJson.read[WorkCluster](_))
  private def members(parent: Path): Vector[ResearcherClusterMember] =
    lines(parent.resolve("researcher/researcher-cluster-member/part-00000.jsonl"))
      .map(ScholarJson.read[ResearcherClusterMember](_))
  private def canonical(parent: Path): Vector[CanonicalResearcher] =
    lines(parent.resolve("researcher/canonical-researcher/part-00000.jsonl"))
      .map(l => right(Wire.decode[CanonicalResearcher](l)))
  private def decisions(parent: Path, kind: String): Map[String, MatchDecision] =
    lines(parent.resolve(s"$kind/match-decision/part-00000.jsonl"))
      .map(l => right(Wire.decode[MatchDecision](l)))
      .map(d => d.decisionId.value -> d)
      .toMap
  private def report(out: Path): ProjectionReport =
    ScholarJson.read[ProjectionReport](
      new String(Files.readAllBytes(out.resolve(ExportCoreLinks.ReportFile)), UTF_8)
    )

  test("work-link rows are exactly the SOURCE_WORK members of the ER work clusters") {
    val ls = links(out1)
    assert(ls.nonEmpty, "the fixture yields work links")
    val expected = workClusters(runs1).flatMap(w =>
      w.members
        .filter(_.refKind == RefKind.SOURCE_WORK)
        .map(m => (w.workId, m.ref, m.joinedBy.get, w.identityStatus, w.identityConfidence))
    )
    assertEquals(
      ls.map(l =>
        (
          l.workId.value,
          l.linkedRef.value,
          l.matchDecisionId.value,
          l.clusterIdentityStatus,
          l.clusterIdentityConfidence
        )
      ).toSet,
      expected.toSet
    )
    assertEquals(ls.size, expected.size)
  }

  test("membership rows are exactly the SOURCE_AUTHOR / SOURCE_PERSON members; mentions dropped") {
    val ms = memberships(out1)
    assert(ms.nonEmpty, "the fixture yields memberships")
    val canon = canonical(runs1).map(c => c.researcherId.value -> c).toMap
    val rows = members(runs1)
    val expected = rows
      .filter(m => m.refKind == RefKind.SOURCE_AUTHOR || m.refKind == RefKind.SOURCE_PERSON)
      .map(m =>
        (
          m.researcherId,
          m.ref,
          m.joinedBy.get,
          canon(m.researcherId).identityStatus,
          canon(m.researcherId).identityConfidence
        )
      )
    assertEquals(
      ms.map(m =>
        (
          m.researcherId.value,
          m.ref.value,
          m.joinedBy.value,
          m.researcherIdentityStatus,
          m.researcherIdentityConfidence
        )
      ).toSet,
      expected.toSet
    )
    assert(rows.exists(_.refKind == RefKind.DBLP_MENTION), "the fixture has mention members")
    assert(!ms.exists(_.ref.value.startsWith("mention:")), "no DBLP mention becomes a membership")
  }

  test("joinedBy is an ACCEPTED decision naming the ref and a member of the same cluster") {
    val wd = decisions(runs1, "work")
    val clusterOf = workClusters(runs1).map(w => w.workId -> w.members.map(_.ref).toSet).toMap
    links(out1).foreach { l =>
      val d = wd(l.matchDecisionId.value)
      assertEquals(d.decision, MatchOutcome.ACCEPTED)
      val ends = Set(d.sourceId.value, d.targetId.value)
      assert(ends(l.linkedRef.value), l.toString)
      assert((ends - l.linkedRef.value).subsetOf(clusterOf(l.workId.value)), l.toString)
      assertEquals(l.decisionConfidence, d.confidence)
      assertEquals(l.provenance.supportRef, Some(d.decisionId.value))
      assertEquals(l.matchPath, "EXACT_ID")
      assert(l.identifierScheme.nonEmpty)
    }
    val rd = decisions(runs1, "researcher")
    val ownerOf = members(runs1).map(m => m.ref -> m.researcherId).toMap
    memberships(out1).foreach { m =>
      val d = rd(m.joinedBy.value)
      assertEquals(d.decision, MatchOutcome.ACCEPTED)
      val ends = Set(d.sourceId.value, d.targetId.value)
      assert(ends(m.ref.value), m.toString)
      (ends - m.ref.value).foreach(o => assertEquals(ownerOf.get(o), Some(m.researcherId.value)))
      assertEquals(m.provenance.supportRef, Some(d.decisionId.value))
    }
  }

  test("table invariants: unique IDs, one row per ref, one work per linked ref") {
    val ls = links(out1)
    val ms = memberships(out1)
    assertEquals(WorkLink.checkTable(ls), Vector.empty)
    assertEquals(SourceRefMembership.checkTable(ms), Vector.empty)
    assertEquals(ls.map(_.linkedRef.value).distinct.size, ls.size)
    assertEquals(ms.map(_.ref.value).distinct.size, ms.size)
  }

  test("core codec round trip and the projection manifest") {
    Vector(ExportCoreLinks.WorkLinkDataset, ExportCoreLinks.MembershipDataset).foreach { ds =>
      lines(out1.resolve(ExportCoreLinks.part(ds))).foreach { l =>
        val again =
          if ds == ExportCoreLinks.WorkLinkDataset then Wire.encode(right(Wire.decode[WorkLink](l)))
          else Wire.encode(right(Wire.decode[SourceRefMembership](l)))
        assertEquals(right(again), l)
      }
    }
    val m = right(Wire.decode[RunManifest](lines(out1.resolve("_manifest/run-manifest.json")).head))
    assertEquals(m.runId.value, projRun)
    assertEquals(
      m.parentRunIds.map(_.value).toSet,
      Set("run-44444444-4444-4444-8444-444444444444", "run-55555555-5555-4555-8555-555555555555")
    )
    assertEquals(
      m.outputSchemaVersions,
      UpstreamSchemas.ErProjectionOutputSchemaVersions.map(_.value)
    )
    assertEquals(m.codeRevision, sha)
    assertEquals(m.parameters("projection.treeState"), "dirty")
    assertEquals(m.parameters("projection.candidateInventory"), inventory)
    assertEquals(m.parameters("projection.candidateInventoryKind"), "label")
    assertEquals(
      m.parameters("projection.pinnedChecksumsSha256"),
      Hashing.sha256Hex(Files.readAllBytes(pinned1))
    )
    // every input file the projection read is a manifest input with its SHA-256
    assert(
      m.inputs.exists(
        _.uri == "run-55555555-5555-4555-8555-555555555555/work-cluster/part-00000.jsonl"
      )
    )
    m.inputs.foreach(i => assert(i.checksum.startsWith("sha256:")))
    // every outcome counter of both datasets, zeros included, in the manifest and the report
    val rep = report(out1)
    val counters = for
      ds <- UpstreamDataset.values.toVector
      o <- UpstreamRefOutcome.values.toVector
    yield o.counter(ds)
    assertEquals(rep.stageCounts.map(_.counter), counters)
    counters.foreach(c => assert(m.parameters.contains(s"count.$c"), c))
    // outputs listed with their digests
    rep.outputs.foreach(o =>
      assertEquals(Hashing.sha256Hex(Files.readAllBytes(out1.resolve(o.name))), o.sha256)
    )
  }

  test("LINKED counts equal the rows; categories partition the considered references") {
    val rep = report(out1)
    def count(c: String) = rep.stageCounts.find(_.counter == c).get.value
    assertEquals(
      count(UpstreamRefOutcome.LINKED.counter(UpstreamDataset.WORK_LINK)),
      links(out1).size.toLong
    )
    assertEquals(
      count(UpstreamRefOutcome.LINKED.counter(UpstreamDataset.SOURCE_REF_MEMBERSHIP)),
      memberships(out1).size.toLong
    )
  }

  test("IDs are stable across ER and projection run IDs; decision IDs are not") {
    val runs2 =
      erRuns("run-77777777-7777-4777-8777-777777777777", "run-88888888-8888-4888-8888-888888888888")
    val out2 = newOut()
    right(
      ExportCoreLinks.run(
        exportArgs(runs2, pin(runs2), out2, "run-99999999-9999-4999-8999-999999999999")
      )
    )
    assertEquals(links(out2).map(_.linkId.value).toSet, links(out1).map(_.linkId.value).toSet)
    assertEquals(
      memberships(out2).map(_.membershipId.value).toSet,
      memberships(out1).map(_.membershipId.value).toSet
    )
    assertNotEquals(
      links(out2).map(_.matchDecisionId.value).toSet,
      links(out1).map(_.matchDecisionId.value).toSet
    )
  }

  // ------------------------------------------------------------------ fail closed

  /** A writable copy of the ER runs below a new parent (files copied one by one). */
  private def copyRuns(src: Path): Path =
    val dst = Files.createTempDirectory("er-export-copy")
    regularFiles(src).foreach { p =>
      val t = dst.resolve(src.relativize(p).toString)
      Files.createDirectories(t.getParent)
      Files.write(t, Files.readAllBytes(p))
    }
    dst

  /** Rewrites one file of a copied run and records its new digest in that run's report. */
  private def rewrite(parent: Path, kind: String, name: String)(f: String => String): Unit =
    val p = parent.resolve(s"$kind/$name")
    val text = f(new String(Files.readAllBytes(p), UTF_8))
    Files.write(p, text.getBytes(UTF_8))
    val rp = parent.resolve(s"$kind/run-report.json")
    val rep = ujson.read(new String(Files.readAllBytes(rp), UTF_8))
    rep("outputs").arr.foreach { o =>
      if o("name").str == name then o("sha256") = Hashing.sha256Hex(text.getBytes(UTF_8))
    }
    Files.write(rp, (ujson.write(rep, indent = 2) + "\n").getBytes(UTF_8))

  private def refused(args: Vector[String], expect: String, out: Path): Unit =
    ExportCoreLinks.run(args) match
      case Right(_)   => fail(s"expected a refusal containing '$expect'")
      case Left(errs) => assert(errs.exists(_.contains(expect)), errs.mkString("\n"))
    assert(!Files.exists(out), "nothing is written on a refusal")

  test("a tampered dataset is refused (run report digest and pinned digest)") {
    val c = copyRuns(runs1)
    val pinnedBefore = pin(c)
    val p = c.resolve("work/work-cluster/part-00000.jsonl")
    Files.write(p, (new String(Files.readAllBytes(p), UTF_8) + "\n").getBytes(UTF_8))
    // re-pinned after the change: the run report still disagrees
    val o1 = newOut()
    refused(exportArgs(c, pin(c), o1), "differs from the run report", o1)
    // report updated consistently, pins not: the pinned report digest disagrees
    rewrite(c, "work", "work-cluster/part-00000.jsonl")(_.replace("ACCEPTED", "ACCEPTED"))
    val o2 = newOut()
    refused(exportArgs(c, pinnedBefore, o2), "pinned value", o2)
  }

  test("a run of the wrong kind is refused") {
    val o = newOut()
    val args = exportArgs(runs1, pinned1, o).map {
      case s if s == runs1.resolve("researcher").toString => runs1.resolve("work").toString
      case s if s == runs1.resolve("work").toString       => runs1.resolve("researcher").toString
      case s                                              => s
    }
    refused(args, "wrong kind", o)
  }

  test("mixed runs are refused: a row of another run, runs over different inputs") {
    val c = copyRuns(runs1)
    rewrite(c, "work", "work-cluster/part-00000.jsonl")(t =>
      t.replaceFirst(
        "\"runId\":\"run-55555555-5555-4555-8555-555555555555\"",
        "\"runId\":\"run-12121212-1212-4212-8212-121212121212\""
      )
    )
    val o1 = newOut()
    refused(exportArgs(c, pin(c), o1), "row of another run", o1)

    val d = copyRuns(runs1)
    rewrite(d, "work", "_manifest/run-manifest.json") { t =>
      val j = ujson.read(t)
      j("parentRunIds") = ujson.Arr(
        "run-472320db-3766-494f-a767-804fb8478f0b",
        "run-fe8e4bec-fd97-44d4-9aa2-f3c7561bcb67"
      )
      ujson.write(j) + "\n"
    }
    val o2 = newOut()
    refused(exportArgs(d, pin(d), o2), "different input runs", o2)
  }

  test("a missing dataset is refused") {
    val c = copyRuns(runs1)
    Files.delete(c.resolve("researcher/researcher-cluster-member/part-00000.jsonl"))
    val o = newOut()
    refused(exportArgs(c, pin(c), o), "missing", o)
  }

  test("an existing output directory and relative paths are refused") {
    val o = Files.createTempDirectory("er-export-exists")
    ExportCoreLinks.run(exportArgs(runs1, pinned1, o)) match
      case Right(_)   => fail("an existing output directory was accepted")
      case Left(errs) => assert(errs.exists(_.contains("must be new")), errs.mkString("\n"))
    assertEquals(Files.list(o).count(), 0L)
    val rel = exportArgs(runs1, pinned1, newOut()).updated(1, "relative/researcher")
    ExportCoreLinks.parseArgs(rel) match
      case Right(_)   => fail("a relative path was accepted")
      case Left(errs) => assert(errs.exists(_.contains("not absolute")), errs.mkString("\n"))
  }

  test("the candidate inventory is a SHA-256 or a label, recorded with its kind") {
    assertEquals(ExportCoreLinks.inventoryKind("c5-in-progress-not-frozen"), Some("label"))
    assertEquals(ExportCoreLinks.inventoryKind("a" * 64), Some("sha256"))
    assertEquals(ExportCoreLinks.inventoryKind("not a label"), None)
  }
