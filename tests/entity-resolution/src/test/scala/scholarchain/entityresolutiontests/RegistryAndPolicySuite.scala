package scholarchain.entityresolutiontests

import java.nio.charset.StandardCharsets.UTF_8
import java.nio.file.{Files, Path}

import scholarchain.core.blocking.CandidateEntityKind
import scholarchain.core.config.EntityResolutionConfig
import scholarchain.core.json.{ScholarJson, Wire}
import scholarchain.core.model.CanonicalResearcher
import scholarchain.entityresolution.eval.{Evaluation, FreezeFile, HeldOutLogEntry}
import scholarchain.entityresolution.resolve.{CodeIdentity, ErVersions, ExtrasDigest}
import scholarchain.entityresolution.resolve.{IssuedResearcherId, KindPolicy, LoadedPolicy}
import scholarchain.entityresolution.resolve.{PolicyDescriptor, RunResolution}
import scholarchain.entityresolution.review.FrozenPolicy
import scholarchain.entityresolutiontests.ErKit.*

// Requirement 4 (ResearcherId never rewritten) across real RunResolution invocations, and the
// ER-4..ER-9d policy rules: the retired threshold sets p0 and p0r2 to p0r11 are refused in any
// casing by every loader (SPEC 24.2, 24.5 m6, 24.10, 24.11, 25.1, 26.1, 27.1, 27.8, 27.9, 27.10,
// 27.11); --issued-registry is RESEARCHER-only.
class RegistryAndPolicySuite extends munit.FunSuite:
  private val R = CandidateEntityKind.RESEARCHER
  private val W = CandidateEntityKind.WORK
  private val at = "2026-11-09T10:00:00Z"
  private val run1 = "run-a1111111-1111-4111-8111-111111111111"
  private val run2 = "run-a2222222-2222-4222-8222-222222222222"
  private val run3 = "run-a3333333-3333-4333-8333-333333333333"

  // SPEC 27.11: p0r12 is the threshold set in force; p0 and p0r2 to p0r11 are retired
  private lazy val confR: Path = policyFile("er-resolution-v1.p0r12.researcher.conf")
  private lazy val confW: Path = policyFile("er-resolution-v1.p0r12.work.conf")
  private def casings(r: String) = Vector(s"p0r$r", s"P0R$r", s"p0R$r", s"P0r$r")
  private val retiredSpellings =
    Vector("p0", "P0") ++ (2 to 11).toVector.flatMap(n => casings(n.toString))

  private def tmp(name: String): Path = Files.createTempDirectory("et-registry").resolve(name)

  private def text(p: Path): String = new String(Files.readAllBytes(p), UTF_8)

  // a copy of a committed configuration with its threshold-set label replaced
  private def relabelled(conf: Path, from: String, to: String): Path =
    val original = text(conf)
    val changed = original.replace(s"er-resolution-v1.$from.", s"er-resolution-v1.$to.")
    assertNotEquals(changed, original, s"precondition: $conf names threshold set $from")
    val p = Files.createTempFile("et-relabelled", ".conf")
    Files.write(p, changed.getBytes(UTF_8))
    p

  // ------------------------------------------------------------------ retired threshold set

  test("retired threshold sets p0 to p0r11 are refused by the config loader; p0r12 loads") {
    assertEquals(LoadedPolicy.load(R, confR).map(_.policy.thresholdSet), Right("p0r12"))
    assertEquals(LoadedPolicy.load(W, confW).map(_.policy.thresholdSet), Right("p0r12"))
    retiredSpellings.foreach { s =>
      assert(KindPolicy.isRetired(s), s)
      assert(LoadedPolicy.load(R, relabelled(confR, "p0r12", s)).isLeft, s"researcher $s loads")
      assert(LoadedPolicy.load(W, relabelled(confW, "p0r12", s)).isLeft, s"work $s loads")
    }
    val historicSets =
      Vector("p0", "p0r2", "p0r3", "p0r4", "p0r5", "p0r6", "p0r7", "p0r8", "p0r9", "p0r10", "p0r11")
    historicSets.map(s => s"er-resolution-v1.$s").foreach { base =>
      Vector(R -> "researcher", W -> "work").foreach { (k, suffix) =>
        val historic = policyFile(s"$base.$suffix.conf")
        assert(
          LoadedPolicy.load(k, historic).isLeft,
          s"the historic $base.$suffix file still loads"
        )
      }
    }
    assert(!KindPolicy.isRetired("p0r12") && !KindPolicy.isRetired("p0r22"), "over-broad match")
    assert(!KindPolicy.isRetired("p0r66") && !KindPolicy.isRetired("p0r100"), "over-broad match")
    assert(!KindPolicy.isRetired("p0r110") && !KindPolicy.isRetired("p0r111"), "over-broad match")
    assert(!KindPolicy.isRetired("p0r1"), "over-broad match: p0r1 is a prefix of p0r10")
  }

  test("retired threshold sets in any casing are refused by fromConfig and combinedVersion") {
    def er(set: String) =
      EntityResolutionConfig(s"er-resolution-v1.$set.researcher", 0.95, 0.1, 0.5, 0.95)
    assert(KindPolicy.fromConfig(R, er("p0r12")).isRight, "control")
    retiredSpellings.foreach { s =>
      assert(KindPolicy.fromConfig(R, er(s)).isLeft, s"fromConfig accepted $s")
      val kinds = Vector(researcherP0, workP0).map(_.copy(thresholdSet = s))
      assert(Evaluation.combinedVersion(kinds).isLeft, s"combinedVersion accepted $s")
    }
    val current = Evaluation.combinedVersion(Vector(researcherP0, workP0))
    assertEquals(current, Right("er-resolution-v1.p0r12"))
  }

  test("a freeze record naming a retired threshold set in any casing is refused by readFreeze") {
    def freezeFor(set: String): Path =
      val kinds = Vector(researcherP0, workP0).map { k =>
        val v = s"er-resolution-v1.$set.${k.kind.toString.toLowerCase}"
        k.copy(thresholdSet = set, policyVersion = v)
      }
      val d = PolicyDescriptor.of(kinds, "none-unavailable")
      val record =
        FrozenPolicy.Record(s"er-resolution-v1.$set", d.digest, "er-review-v1", "0" * 64, at)
      val code = CodeIdentity("f" * 40, "clean", "2" * 64, CodeIdentity.Method, "3" * 64, "4" * 64)
      val f = tmp("freeze.json")
      Files.createDirectories(f.getParent)
      val file = FreezeFile(
        FreezeFile.Schema,
        record,
        d,
        Some("1" * 64),
        Some(code),
        Some(ExtrasDigest.Empty),
        Some(f.getParent.toRealPath().resolve(HeldOutLogEntry.FileName).toString),
        Some(ErVersions.TreeStateSource)
      )
      Files.write(f, ScholarJson.write(file, indent = 2).getBytes(UTF_8))
      f
    assert(Evaluation.readFreeze(freezeFor("p0r12")).isRight, "control")
    retiredSpellings.foreach(s =>
      assert(Evaluation.readFreeze(freezeFor(s)).isLeft, s"readFreeze accepted $s")
    )
  }

  test("a run with a retired configuration is refused and writes nothing") {
    retiredSpellings.foreach { s =>
      val out = tmp(s"retired-$s")
      val args = runArgs("RESEARCHER", relabelled(confR, "p0r12", s), out, run1, runs(full), None)
      assert(RunResolution.run(args).isLeft, s"a run under $s was accepted")
      assert(!Files.exists(out), s"a refused $s run wrote output")
    }
  }

  // ------------------------------------------------------------------ runs

  private def researcher(i: Int, name: String, ids: Ids) =
    val title = s"Registry Paper Number $i"
    dblpWork(s"conf/et/Rg$i", title, Some(s"10.5555/rg$i"), Vector(name -> ids))

  private val full = Data(
    Vector(
      researcher(1, "Ana Registry", Vector(orc -> orcidA)),
      researcher(2, "Ben Registry", noIds),
      researcher(3, "Cal Registry", noIds)
    )
  )
  // run 2: the work of Cal Registry is absent
  private val partial = full.copy(works = full.works.take(2))

  private def runArgs(
      kind: String,
      conf: Path,
      out: Path,
      runId: String,
      dirs: (Path, Path),
      registry: Option[Path]
  ): Vector[String] =
    Vector(
      "--kind",
      kind,
      "--config",
      conf.toString,
      "--out",
      out.toString,
      "--code-revision",
      codeRevision,
      "--run-id",
      runId,
      "--created-at",
      at
    ) ++ registry.toVector.flatMap(r => Vector("--issued-registry", r.toString)) ++
      Vector(dirs._1.toString, dirs._2.toString)

  private def runs(d: Data): (Path, Path) = writeRuns(Files.createTempDirectory("et-reg-runs"), d)

  private def resolve(conf: Path, runId: String, d: Data, registry: Option[Path]): Path =
    val out = tmp(runId)
    right(RunResolution.run(runArgs("RESEARCHER", conf, out, runId, runs(d), registry)))
    out

  private def registryOf(out: Path): Path = out.resolve("issued-researcher-id/part-00000.jsonl")

  private def lines(p: Path): Vector[String] = text(p).split("\n").toVector.filter(_.nonEmpty)

  private def entries(out: Path): Vector[IssuedResearcherId] =
    lines(registryOf(out)).map(l => ScholarJson.read[IssuedResearcherId](l))

  private def canonical(out: Path): Map[String, String] =
    val cs = lines(out.resolve("canonical-researcher/part-00000.jsonl"))
      .map(l => right(Wire.decode[CanonicalResearcher](l)))
    cs.flatMap(c => c.memberMentionIds.map(m => m.value -> c.researcherId.value)).toMap

  test("--issued-registry is refused for a WORK run, accepted for a RESEARCHER run") {
    val reg = Files.createTempFile("et-registry", ".jsonl")
    val dirs = runs(full)
    val outW = tmp("work")
    val w = RunResolution.run(runArgs("WORK", confW, outW, run1, dirs, Some(reg)))
    assert(w.isLeft, "a WORK run accepted an issued registry")
    assert(!Files.exists(outW), "a refused run wrote output")
    val r = RunResolution.parseArgs(runArgs("RESEARCHER", confR, tmp("r"), run1, dirs, Some(reg)))
    assert(r.isRight, r.toString)
  }

  // SPEC 27.11: the in-force set is p0r12 (p0r2 to p0r11 retired); the scenario is unchanged
  test("three runs (p0r12, p0r12 with an absent anchor, another label) never rewrite an ID") {
    val o1 = resolve(confR, run1, full, None)
    val first = entries(o1)
    assertEquals(first.size, 3, s"precondition: one issued ID per researcher: $first")
    assert(first.exists(_.researcherId == s"orcid:$orcidA"), first)
    val o2 = resolve(confR, run2, partial, Some(registryOf(o1)))
    val t3 = relabelled(confR, "p0r12", "t3")
    val o3 = resolve(t3, run3, full, Some(registryOf(o2)))
    Vector(o2 -> "run 2", o3 -> "run 3").foreach { (o, which) =>
      val now = entries(o)
      first.foreach { e =>
        val same = now.filter(_.anchorMentionId == e.anchorMentionId)
        assertEquals(same.map(_.researcherId), Vector(e.researcherId), s"$which: $e")
        assertEquals(same.map(_.issuedRunId), Vector(run1), s"$which: issuing run rewritten")
        assertEquals(same.map(_.policyVersion), Vector(e.policyVersion), s"$which: $e")
        assertEquals(same.map(_.basis), Vector("reused"), s"$which: $e")
      }
      assertEquals(now.map(_.researcherId).distinct.size, now.size, s"$which: duplicate IDs")
    }
    val absent = mention("conf/et/Rg3")
    assert(!canonical(o2).contains(absent), "precondition: the anchor is absent from run 2")
    val ids1 = canonical(o1)
    assertEquals(canonical(o3), ids1, "run 3 rewrote an issued ResearcherId")
    val fresh = canonical(resolve(t3, run3, full, None))
    assertNotEquals(fresh(mention("conf/et/Rg2")), ids1(mention("conf/et/Rg2")), "control")
  }
