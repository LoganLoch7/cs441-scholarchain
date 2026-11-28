package scholarchain.entityresolution.resolve

import java.nio.file.{Files, Path, Paths}

import scala.jdk.CollectionConverters.*

import scholarchain.core.blocking.{CandidateEntityKind, CandidateFeatures}
import scholarchain.core.id.RunId
import scholarchain.core.model.{AuthorMention, ExternalIdentifier, SourceAuthor}
import scholarchain.core.provenance.Provenance
import scholarchain.entityresolution.io.{InputSharing, MetadataPool}
import scholarchain.entityresolution.review.{BuildReviewQueue, ReviewFixtures, ReviewInputs}
import scholarchain.entityresolution.review.ReviewFixtures.right

// HA18: sharing of repeated provenance metadata and policy strings. Sharing changes object
// identity only: every value, ordering, decision, cluster, registry entry and output byte must be
// identical with sharing enabled and disabled (capacity-0 pool, the test seam).
class MetadataSharingSuite extends munit.FunSuite:
  // a distinct String instance with the same characters
  private def copyOf(s: String): String = new String(s.toCharArray)

  private def runId(s: String): RunId = right(RunId.parse(copyOf(s)))

  private val idA = "run-11111111-1111-4111-8111-111111111111"
  private val idB = "run-22222222-2222-4222-8222-222222222222"

  // ------------------------------------------------------------------ MetadataPool

  test("pool: repeated values are shared (reference equality), distinct values unaffected") {
    val pool = MetadataPool(MetadataPool.Default)
    val a1 = copyOf("blocking-v1")
    val a2 = copyOf("blocking-v1")
    val b = copyOf("normalize-v1")
    assert(!(a1 eq a2))
    val s1 = pool.share(a1)
    val s2 = pool.share(a2)
    val sb = pool.share(b)
    assert(s1 eq a1, "the first occurrence becomes the shared instance")
    assert(s2 eq a1, "a later equal value is replaced by the shared instance")
    assert(sb eq b)
    assertEquals(sb, "normalize-v1")
    assert(!(sb eq s1))
    assertEquals(pool.entries, 2)
    assertEquals(pool.retainedChars, ("blocking-v1".length + "normalize-v1".length).toLong)
  }

  test("pool: Unicode values are merged only when exactly equal (no normalization, no folding)") {
    val pool = MetadataPool(MetadataPool.Default)
    val composed = "café"
    val decomposed = "café" // equal to `composed` only after NFC normalization
    val nonBmp = "x𝐀y" // MATHEMATICAL BOLD CAPITAL A, a surrogate pair
    val combining = "ạ̈" // a, combining diaeresis, combining dot below
    val reordered = "ạ̈" // the canonically equivalent order of the same marks
    val values = Vector(composed, decomposed, nonBmp, combining, reordered, "Label", "label", "x ")
    val first = values.map(v => pool.share(copyOf(v)))
    first.zip(values).foreach((s, v) => assertEquals(s, v))
    assertEquals(identities(first), values.size, "no two different values were merged")
    values.zip(first).foreach { (v, s) =>
      val again = pool.share(copyOf(v))
      assert(again eq s, s"exact copy of $v not shared")
      assertEquals(again.codePoints.toArray.toVector, v.codePoints.toArray.toVector)
    }
    val x = pool.share(copyOf("x"))
    assertEquals(x, "x")
    assert(!(x eq first.last), "'x' and 'x ' stay distinct")
    assertEquals(pool.entries, values.size + 1)
  }

  test("pool: entries bound; once reached new values pass through unpooled, old ones stay shared") {
    val pool = MetadataPool(MetadataPool.Limits(2, 64, 1000L, 4))
    val a = pool.share(copyOf("a1"))
    val b = pool.share(copyOf("b1"))
    val c1 = copyOf("c1")
    assert(pool.share(c1) eq c1)
    val c2 = copyOf("c1")
    assert(pool.share(c2) eq c2, "a value refused by the bound is never pooled later")
    assert(pool.share(copyOf("a1")) eq a)
    assert(pool.share(copyOf("b1")) eq b)
    assertEquals(pool.entries, 2)
    assertEquals(pool.pooledStrings.toSet, Set("a1", "b1"))
  }

  test("pool: per-string size bound; an oversize string passes through unchanged and unpooled") {
    val pool = MetadataPool(MetadataPool.Limits(100, 8, 1000L, 4))
    val long1 = copyOf("123456789")
    val long2 = copyOf("123456789")
    assert(pool.share(long1) eq long1)
    val r = pool.share(long2)
    assert(r eq long2, "an oversize value is not shared")
    assertEquals(r, "123456789")
    val ok = copyOf("12345678")
    assert(pool.share(ok) eq ok)
    assert(pool.share(copyOf("12345678")) eq ok, "a value at the bound is pooled")
    assertEquals(pool.pooledStrings, Vector("12345678"))
  }

  test("pool: total-character bound") {
    val pool = MetadataPool(MetadataPool.Limits(100, 64, 10L, 4))
    val a = pool.share(copyOf("abcdef")) // 6 characters
    val b1 = copyOf("ghijk") // 6 + 5 > 10: refused
    assert(pool.share(b1) eq b1)
    val b2 = copyOf("ghijk")
    assert(pool.share(b2) eq b2)
    val c = pool.share(copyOf("lmno")) // 6 + 4 = 10: admitted
    assert(pool.share(copyOf("lmno")) eq c)
    assert(pool.share(copyOf("abcdef")) eq a)
    assertEquals(pool.retainedChars, 10L)
    assertEquals(pool.pooledStrings.toSet, Set("abcdef", "lmno"))
  }

  test("pool: capacity 0 (Disabled) pools nothing") {
    val pool = MetadataPool(MetadataPool.Disabled)
    val a1 = copyOf("blocking-v1")
    val a2 = copyOf("blocking-v1")
    assert(pool.share(a1) eq a1)
    assert(pool.share(a2) eq a2)
    val r1 = runId(idA)
    val r2 = runId(idA)
    assert(pool.shareRunId(r1).value eq r1.value)
    assert(pool.shareRunId(r2).value eq r2.value)
    val v = Vector(r1)
    assert(pool.shareRunIds(v) eq v)
    assertEquals(pool.entries, 0)
  }

  test("pool: run IDs and run-ID lists are shared, re-typed without change; list length bound") {
    val pool = MetadataPool(MetadataPool.Limits(100, 64, 1000L, 2))
    val r1 = runId(idA)
    val r2 = runId(idA)
    val s1 = pool.shareRunId(r1)
    val s2 = pool.shareRunId(r2)
    assert(s2.value eq s1.value)
    assertEquals(s2, r2)
    val l1 = Vector(runId(idA), runId(idB))
    val l2 = Vector(runId(idA), runId(idB))
    val sl1 = pool.shareRunIds(l1)
    val sl2 = pool.shareRunIds(l2)
    assertEquals(sl1, l1)
    assert(sl2 eq sl1, "equal lists share one instance")
    assert(sl1.head.value eq s1.value)
    val long1 = pool.shareRunIds(Vector.fill(3)(runId(idA)))
    val long2 = pool.shareRunIds(Vector.fill(3)(runId(idA)))
    assertEquals(long2, Vector.fill(3)(r1))
    assert(!(long2 eq long1), "a list over the length bound is not pooled")
    assert(long2.forall(_.value eq s1.value), "its elements are still shared")
  }

  test("pool: the entries bound reached through lists; later values and lists pass unchanged") {
    val pool = MetadataPool(MetadataPool.Limits(2, 64, 1000L, 4))
    val l1 = pool.shareRunIds(Vector(runId(idA))) // idA string (1) + the list (2)
    assertEquals(pool.entries, 2)
    assert(pool.shareRunIds(Vector(runId(idA))) eq l1, "the pooled list is still shared")
    val x = copyOf("blocking-v1")
    assert(pool.share(x) eq x, "a new string past the entries bound is not pooled")
    val lb = Vector(runId(idB))
    val rb = pool.shareRunIds(lb)
    assert(rb eq lb, "a new list past the entries bound is returned unchanged")
    assert(!(pool.shareRunIds(Vector(runId(idB))) eq rb), "and is not pooled")
    assertEquals(pool.entries, 2)
    assertEquals(pool.pooledStrings, Vector(idA))
  }

  test("pool: a list is pooled only when every element is a pooled string") {
    // character bound: idA (40 characters) fits in 50, idB does not
    val pool = MetadataPool(MetadataPool.Limits(100, 64, 50L, 4))
    val sa = pool.share(copyOf(idA))
    val mixed = Vector(runId(idA), runId(idB))
    val m1 = pool.shareRunIds(mixed)
    assertEquals(m1, mixed)
    assert(m1.head.value eq sa, "the pooled element is shared")
    assert(m1(1).value eq mixed(1).value, "the refused element stays the original, unpooled")
    val m2 = pool.shareRunIds(Vector(runId(idA), runId(idB)))
    assert(!(m2 eq m1), "a list with a refused element is not pooled")
    assert(!(m2(1).value eq m1(1).value), "its refused element is not retained or shared")
    assertEquals(pool.pooledStrings, Vector(idA))
    assertEquals(pool.entries, 1)
    assertEquals(pool.retainedChars, idA.length.toLong)
    // all elements pooled: the list is admitted
    val a1 = pool.shareRunIds(Vector(runId(idA)))
    assert(pool.shareRunIds(Vector(runId(idA))) eq a1, "an all-pooled list is shared")
    assertEquals(pool.entries, 2)
    assertEquals(pool.retainedChars, idA.length.toLong, "a list adds no characters")
    // length bound: run IDs (40 characters) over maxStringLength 39 are never pooled
    val short = MetadataPool(MetadataPool.Limits(100, 39, 1000L, 4))
    val one = Vector(runId(idA))
    assert(short.shareRunIds(one) eq one, "returned unchanged")
    assert(!(short.shareRunIds(Vector(runId(idA))) eq one), "not pooled")
    assertEquals(short.entries, 0)
  }

  test("pool: invocation-scoped, never global: separate pools share nothing") {
    val p1 = MetadataPool(MetadataPool.Default)
    val p2 = MetadataPool(MetadataPool.Default)
    val a = copyOf("dblp-xml-2026-11-01")
    assert(p1.share(a) eq a)
    val b = copyOf("dblp-xml-2026-11-01")
    assert(p2.share(b) eq b, "a second pool does not see the first pool's entries")
    assertEquals(MetadataPool(MetadataPool.Default).entries, 0)
  }

  // ------------------------------------------------------------------ input loading

  private lazy val runDirs: Vector[Path] =
    ReviewFixtures.writeRuns(Files.createTempDirectory("er-sharing-runs"))

  private def ext(e: ExternalIdentifier): Vector[Provenance] = Vector(e.provenance)

  private def mention(m: AuthorMention): Vector[Provenance] =
    m.provenance +: m.sourceAuthorIds.flatMap(ext)

  private def author(a: SourceAuthor): Vector[Provenance] =
    (a.sourceAuthorIds ++ a.affiliations).flatMap(ext)

  // every provenance of the loaded inputs, nested ones included
  private def provenances(in: ReviewInputs): Vector[Provenance] =
    val works = in.works.map(_.value).flatMap { w =>
      w.provenance +: (w.authors.flatMap(mention) ++ w.externalIds.flatMap(ext))
    }
    val sourceWorks = in.sourceWorks.map(_.value).flatMap { w =>
      w.provenance +: (w.externalIds.flatMap(ext) ++ w.authors.flatMap(author))
    }
    val persons = in.persons.map(_.value).flatMap { p =>
      p.provenance +: p.employments.flatMap(_.organizationId.toVector.flatMap(ext))
    }
    val blocking = in.signatures.map(_.value.provenance) ++ in.blocks.map(_.value.provenance)
    val members = in.members.map(_.value.provenance) ++ in.groups.map(_.value.provenance)
    val candidates = in.candidates.map(_.value.provenance)
    val source = works ++ in.metadata.map(_.value.provenance) ++ sourceWorks ++ persons
    source ++ blocking ++ members ++ candidates

  private def provStrings(p: Provenance): Vector[String] =
    val labels = p.snapshot.toVector ++ p.policyVersion.toVector
    Vector(p.runId.value, p.step, p.stepVersion) ++ p.inputRunIds.map(_.value) ++ labels

  // every string of the pooled fields (InputSharing), with repetitions
  private def metadataStrings(in: ReviewInputs): Vector[String] =
    val sigs = in.signatures.map(_.value).flatMap(s => Vector(s.blockingVersion, s.runId.value))
    val blocks = in.blocks.map(_.value).flatMap(k => Vector(k.blockingVersion, k.runId.value))
    val members = in.members.map(_.value).flatMap(m => Vector(m.blockingVersion, m.runId.value))
    val candidates = in.candidates.map(_.value).flatMap { c =>
      val versions = Vector(c.blockingVersion, c.featureVersion, c.normalizeVersion)
      versions ++ Vector(c.datasetSnapshot, c.runId.value) ++ c.features.keys
    }
    provenances(in).flatMap(provStrings) ++ sigs ++ blocks ++ members ++ candidates

  private def identities(xs: Vector[String]): Int =
    val seen = java.util.IdentityHashMap[String, Boolean]()
    xs.foreach(s => seen.put(s, true))
    seen.size

  test("load: shared and unshared inputs are equal, field by field and in iteration order") {
    val shared = right(ReviewInputs.load(runDirs))
    val plain = right(ReviewInputs.load(runDirs, MetadataPool.Disabled))
    assertEquals(shared, plain)
    val sharedFeatures = shared.candidates.map(_.value.features.toVector)
    val plainFeatures = plain.candidates.map(_.value.features.toVector)
    assertEquals(sharedFeatures, plainFeatures)
    assertEquals(metadataStrings(shared), metadataStrings(plain))
    assertEquals(shared.files, plain.files)
  }

  test("load: repeated metadata is one instance per value; distinct values are untouched") {
    val shared = right(ReviewInputs.load(runDirs))
    val plain = right(ReviewInputs.load(runDirs, MetadataPool.Disabled))
    val ms = metadataStrings(shared)
    val distinct = ms.distinct.size
    // in-test measurement (not a heap claim): distinct String instances among the pooled fields
    val sharedIds = identities(ms)
    val plainIds = identities(metadataStrings(plain))
    assertEquals(sharedIds, distinct, s"shared: $sharedIds instances for $distinct values")
    assert(plainIds > sharedIds, s"unshared $plainIds vs shared $sharedIds instances")
    // run IDs of the two input runs: one instance each across every record
    val provs = provenances(shared)
    val runIds = provs.map(_.runId.value) ++ provs.flatMap(_.inputRunIds.map(_.value))
    runIds.groupBy(identity).values.foreach(g => assert(g.forall(_ eq g.head)))
    // feature names are the core constants
    val keys = CandidateFeatures.ResearcherKeys ++ CandidateFeatures.WorkKeys
    shared.candidates.flatMap(_.value.features.keys).foreach { k =>
      assert(keys.find(_ == k).exists(_ eq k), s"feature key $k is not the constant")
    }
  }

  test("load: high-cardinality names, identifiers and source text are never pooled") {
    val pool = MetadataPool(MetadataPool.Default)
    val in = right(ReviewInputs.loadWith(runDirs, pool))
    val pooled = pool.pooledStrings.toSet
    assert(pooled.nonEmpty)
    assert(pooled.subsetOf(metadataStrings(in).toSet), pooled.toString)
    val works = in.works.map(_.value).flatMap { w =>
      val names = w.authors.flatMap(m => Vector(m.name, m.normalizedName, m.mentionId.value))
      val ids = Vector(w.workId.value, w.sourceRecordId.value) ++ w.doi.toVector.map(_.raw)
      Vector(w.title, w.normalizedTitle) ++ names ++ ids
    }
    val sourceWorks = in.sourceWorks.map(_.value).flatMap { w =>
      val authors = w.authors.flatMap(a => a.name +: a.rawAffiliations)
      Vector(w.title, w.sourceRecordId.value) ++ authors
    }
    val sigs = in.signatures.map(_.value).flatMap(s => Vector(s.ref.value, s.signatureDigest))
    val candidates = in.candidates.map(_.value).flatMap { c =>
      Vector(c.pairId.value, c.refA.value, c.refB.value) ++ c.blockKeys
    }
    val pointers = provenances(in).flatMap { p =>
      p.sourceRecordId.map(_.value).toVector ++ p.supportRef.toVector
    }
    val forbidden = works ++ sourceWorks ++ sigs ++ candidates ++ pointers
    assert(forbidden.nonEmpty)
    forbidden.foreach(f => assert(!pooled(f), s"'$f' was pooled"))
    // equal sourceRecordId values in separate provenances stay separate instances
    val srcIds = provenances(in).flatMap(_.sourceRecordId.map(_.value))
    val repeated = srcIds.groupBy(identity).values.filter(_.size > 1).toVector
    assert(repeated.nonEmpty, "the fixture has repeated sourceRecordIds")
    repeated.foreach(g => assert(identities(g) > 1, s"${g.head} was shared"))
  }

  test("load: each load uses its own pool (no instance is shared across loads)") {
    val a = right(ReviewInputs.load(runDirs))
    val b = right(ReviewInputs.load(runDirs))
    assertEquals(a, b)
    val ra = a.candidates.head.value.provenance.runId.value
    val rb = b.candidates.head.value.provenance.runId.value
    assertEquals(ra, rb)
    assert(!(ra eq rb), "a run ID instance leaked from one load into another")
    assert(!(a.works.head.value.provenance.step eq b.works.head.value.provenance.step))
  }

  test("InputSharing.disabled returns every record unchanged (same instance)") {
    val plain = right(ReviewInputs.load(runDirs, MetadataPool.Disabled))
    val sh = InputSharing.disabled
    plain.works.foreach(l => assert(sh.work(l.value) eq l.value))
    plain.sourceWorks.foreach(l => assert(sh.sourceWork(l.value) eq l.value))
    plain.candidates.foreach(l => assert(sh.candidate(l.value) eq l.value))
    plain.members.foreach(l => assert(sh.member(l.value) eq l.value))
    plain.persons.foreach(l => assert(sh.person(l.value) eq l.value))
  }

  // ------------------------------------------------------------------ policy constants

  private def sign(p: Double): String = if p >= 0 then s"+$p" else p.toString

  private def formula(feature: String, b: Bin, suffix: String = ""): Contribution =
    Contribution(s"w:$feature:${b.label}:${sign(b.points)}$suffix", b.points)

  test("er-score-v1 contributions are constants equal to the per-call rule formula") {
    val sameWork = "work.doiEqual=1&position.absDiff"
    val featureRules = Scorer.Researcher ++ Vector(Scorer.Affiliation) ++ Scorer.Work
    val rules = featureRules.flatMap(r => r.bins.map(b => formula(r.feature, b)))
    val big = Scorer.Coauthor.map(b => formula("coauthor.jaccard", b, ":shared>=2.0"))
    val small = Scorer.CoauthorSmall.map(b => formula("coauthor.jaccard", b, ":shared<2.0"))
    val same = Scorer.SameWorkPosition.flatMap { b =>
      val held = s"w:$sameWork:${b.label}:+0.0:doi-group-duplicate"
      Vector(formula(sameWork, b), Contribution(held, 0.0))
    }
    assertEquals(Scorer.constantContributions, rules ++ big ++ small ++ same)
    val ruleIds = Scorer.constantContributions.map(_.rule)
    assert(ruleIds.contains("w:name.familyEqual:eq1.0:+1.0"))
    assert(ruleIds.contains("w:coauthor.jaccard:eq0.0:-0.5:shared<2.0"))
    val f = Map(
      "name.jw" -> 0.98,
      "name.familyEqual" -> 1.0,
      "name.initialsCompatible" -> 0.0,
      "coauthor.jaccard" -> 0.0,
      "work.doiEqual" -> 1.0,
      "position.absDiff" -> 0.0
    )
    val s1 = Scorer.score(CandidateEntityKind.RESEARCHER, f)
    val s2 = Scorer.score(CandidateEntityKind.RESEARCHER, f)
    assertEquals(s1, s2)
    assert(s1.contributions.nonEmpty)
    s1.contributions.zip(s2.contributions).foreach((a, b) => assert(a eq b))
    val dup = Scorer.score(CandidateEntityKind.RESEARCHER, f, doiGroupDuplicate = true)
    assert(dup.contributions.exists(_.rule.endsWith(":+0.0:doi-group-duplicate")))
  }

  test("decision header labels are shared constants equal to the per-decision formula") {
    assertHeaderLabels(CandidateEntityKind.RESEARCHER)
  }

  test("WORK decision header labels are shared constants equal to the per-decision formula") {
    assertHeaderLabels(CandidateEntityKind.WORK)
  }

  private def assertHeaderLabels(kind: CandidateEntityKind): Unit =
    val c = ErFixtures.ctx(kind)
    val ds = ErFixtures.decide(ErFixtures.base, c)
    assert(ds.size >= 2, s"$kind: ${ds.size} decisions")
    assert(ds.forall(_.pair.kind == kind))
    ds.foreach { d =>
      val h = d.decision.rulesFired
      assertEquals(h(0), s"path:${d.path}")
      assertEquals(h(1), s"entity:${d.pair.kind}")
      assertEquals(h(2), s"features:${CandidateFeatures.Version}")
      assertEquals(h(3), s"score:${ErVersions.Score}")
      assertEquals(h(4), s"thresholds:${c.policy.policyVersion}")
      assertEquals(h(8), s"generatedBy:${d.pair.generatedBy}")
    }
    for i <- Vector(0, 1, 2, 3, 4, 8) do
      val byValue = ds.map(_.decision.rulesFired(i)).groupBy(identity).values
      byValue.foreach(g => assert(g.forall(_ eq g.head), s"label $i not shared: ${g.head}"))

  // ------------------------------------------------------------------ end to end

  private val sha = "0123456789abcdef0123456789abcdef01234567"

  private def policyFile(name: String): Path =
    Vector(Paths.get("modules/entity-resolution/policy", name), Paths.get("policy", name))
      .find(Files.isRegularFile(_))
      .getOrElse(fail(s"policy file $name not found"))

  private def args(kind: String, run: String, registry: Option[Path]): RunResolution.Args =
    val conf = policyFile(s"er-resolution-v1.p0r12.${kind.toLowerCase}.conf")
    val out = Files.createTempDirectory("er-sharing-out").resolve("o")
    val base = Vector(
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
      "2026-11-16T12:00:00Z",
      "--tree-state",
      "clean"
    )
    val reg = registry.toVector.flatMap(p => Vector("--issued-registry", p.toString))
    right(RunResolution.parseArgs(base ++ reg ++ runDirs.map(_.toString)))

  private def written(files: Vector[(String, Array[Byte])]): Vector[(String, Vector[Byte])] =
    val dir = Files.createTempDirectory("er-sharing-write").resolve("out")
    right(BuildReviewQueue.writeFiles(dir, files))
    val s = Files.walk(dir)
    try
      s.iterator()
        .asScala
        .filter(Files.isRegularFile(_))
        .toVector
        .map(p => dir.relativize(p).toString -> Files.readAllBytes(p).toVector)
        .sortBy(_._1)
    finally s.close()

  private def both(a: RunResolution.Args): (RunOutput, RunOutput) =
    val disabled = MetadataPool.Disabled
    val on = right(RunResolution.resolve(a, Adjudicator.Unavailable, Vector.empty))
    val off = right(RunResolution.resolve(a, Adjudicator.Unavailable, Vector.empty, disabled))
    (on, off)

  private def assertIdentical(on: RunOutput, off: RunOutput): Unit =
    assertEquals(on.files.map(_._1), off.files.map(_._1))
    on.files.zip(off.files).foreach { case ((n, x), (_, y)) =>
      assert(java.util.Arrays.equals(x, y), s"$n differs with sharing enabled")
    }
    assertEquals(on.report, off.report)
    assertEquals(written(on.files), written(off.files))

  test("RESEARCHER and WORK runs: sharing on and off give byte-identical outputs") {
    val (r1, r0) = both(args("RESEARCHER", "run-66666666-6666-4666-8666-666666666666", None))
    assertIdentical(r1, r0)
    assert(r1.files.exists(_._1.startsWith("match-decision/")))
    val (w1, w0) = both(args("WORK", "run-77777777-7777-4777-8777-777777777777", None))
    assertIdentical(w1, w0)
  }

  test("registry continuity: a run reusing the issued registry is identical with and without") {
    val (first, _) = both(args("RESEARCHER", "run-88888888-8888-4888-8888-888888888888", None))
    val issued = first.files.find(_._1 == RunOutputs.part("issued-researcher-id")).get._2
    val reg = Files.createTempFile("er-sharing-registry", ".jsonl")
    Files.write(reg, issued)
    val next = args("RESEARCHER", "run-99999999-9999-4999-8999-999999999999", Some(reg))
    val (on, off) = both(next)
    assertIdentical(on, off)
  }
