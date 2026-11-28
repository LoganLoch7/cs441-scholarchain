package scholarchain.entityresolutiontests

import java.nio.file.{Files, Path}

import scala.collection.immutable.ListMap
import scala.collection.mutable
import scala.jdk.CollectionConverters.*

import scholarchain.core.blocking.{CandidateBlock, CandidateBlockMember, CandidateFeatures}
import scholarchain.core.enums.SourceType
import scholarchain.core.id.RunId
import scholarchain.core.json.{RecordCodec, ScholarJson, Wire}
import scholarchain.core.model.{ExternalIdentifier, SourcePerson, SourceWork, WorkRecord}
import scholarchain.core.provenance.Provenance
import scholarchain.entityresolution.io.{InputSharing, Loaded, MetadataPool}
import scholarchain.entityresolution.resolve.{Adjudicator, RunOutput, RunOutputs, RunResolution}
import scholarchain.entityresolution.review.{BuildReviewQueue, ReviewInputs}
import scholarchain.entityresolution.testengineer.PoolSeam
import scholarchain.entityresolutiontests.ErKit.*

// HA18, independent adversarial verification of bounded metadata string sharing (R-A). Sharing may
// change object identity only: every decision, ordering, registry assignment and output byte must
// be identical with sharing enabled (default and adversarial bounds) and disabled.
// Angles not covered by the owner's MetadataSharingSuite (which uses the module's ReviewFixtures):
//   - independent synthetic runs (ErKit) with per-record DISTINCT step names, step versions,
//     snapshots differing only by case, policy versions differing only by case, and run-ID lists of
//     the same elements in different orders;
//   - the DEFAULT MaxTotalChars bound crossed in the middle of a real load (a 3401-element run-ID
//     list), so pooled and passthrough values are mixed in one input; the result is still equal to
//     the unshared load and every output byte is identical;
//   - adversarial small bounds through the public resolve seam (1 and 5 entries, 12-character
//     strings with a 60-character budget and 1-element lists, 0-length strings only), each
//     compared byte for byte with the disabled run, both kinds;
//   - strings exactly at and one over the DEFAULT MaxLength through a real load;
//   - the exact DEFAULT bounds (4096 entries, 1024 x 128 = 131072 characters, 16-element lists)
//     and empty strings at the pool level;
//   - Unicode-normalization, case-folding (including the Kelvin sign, sharp s and the fi
//     ligature), whitespace and empty variants through InputSharing.provenance with serialization
//     compared byte for byte;
//   - feature maps with unknown and case-variant keys: order, map kind and unknown-key instances
//     preserved;
//   - the production entry point RunResolution.run (default sharing) writing exactly the files of
//     the disabled in-memory run;
//   - registry carry-forward in every combination of sharing in the first and second run;
//   - consecutive invocations in one JVM with a different fixture in between (no state leak).
// Synthetic records only; every file lives in a temporary directory.
class MetadataSharingAdversarialSuite extends munit.FunSuite:
  private val runCreatedAt = "2026-11-15T12:00:00Z"
  private val erRun1 = "run-e3333333-3333-4333-8333-333333333333"
  private val erRun2 = "run-e4444444-4444-4444-8444-444444444444"

  private def copyOf(s: String): String = new String(s.toCharArray)

  // a distinct, valid run ID per i (never one of the ErKit run IDs)
  private def rid(i: Int): RunId = right(RunId.parse(f"run-$i%08x-aaaa-4aaa-8aaa-$i%012x"))

  private def ridCopy(r: RunId): RunId = right(RunId.parse(copyOf(r.value)))

  private def identities(xs: Iterable[AnyRef]): Int =
    val seen = java.util.IdentityHashMap[AnyRef, java.lang.Boolean]()
    xs.foreach(x => seen.put(x, java.lang.Boolean.TRUE))
    seen.size

  // ------------------------------------------------------------------ fixture

  private val ann = "Ann Sharetest" -> Vector(orc -> orcidA)
  private val bea = "Bea Sharetest" -> noIds
  private val title1 = "Sharing Test Paper One"
  private val title2 = "Sharing Test Paper Two"
  private val data = Data(
    Vector(
      dblpWork("conf/et/Sh1", title1, Some("10.5555/sh1"), Vector(ann, bea)),
      dblpWork("conf/et/Sh2", title2, None, Vector(bea))
    ),
    sourceWorks = Vector(
      oaWork("W9700000001", title1, Some("10.5555/sh1"), Vector("Ann Sharetest" -> noIds, bea)),
      oaWork("W9700000002", title2, None, Vector(bea))
    ),
    persons = Vector(person(orcidA, "Ann", "Sharetest", Vector("10.5555/sh1"))),
    candidatePairs = Vector(
      "dblp:conf/et/Sh2" -> "openalex:W9700000002",
      mention("conf/et/Sh2") -> oaAuthor("W9700000002")
    )
  )

  private lazy val base: ReviewInputs = inputs(data)

  private type PF = Provenance => Provenance

  private def extP(e: ExternalIdentifier, f: PF): ExternalIdentifier =
    e.copy(provenance = f(e.provenance))

  private def workP(w: WorkRecord, f: PF): WorkRecord =
    w.copy(
      authors = w.authors.map(m =>
        m.copy(sourceAuthorIds = m.sourceAuthorIds.map(extP(_, f)), provenance = f(m.provenance))
      ),
      externalIds = w.externalIds.map(extP(_, f)),
      provenance = f(w.provenance)
    )

  private def sourceWorkP(w: SourceWork, f: PF): SourceWork =
    w.copy(
      externalIds = w.externalIds.map(extP(_, f)),
      authors = w.authors.map(a =>
        a.copy(
          sourceAuthorIds = a.sourceAuthorIds.map(extP(_, f)),
          affiliations = a.affiliations.map(extP(_, f))
        )
      ),
      provenance = f(w.provenance)
    )

  private def personP(p: SourcePerson, f: PF): SourcePerson =
    p.copy(
      employments =
        p.employments.map(e => e.copy(organizationId = e.organizationId.map(extP(_, f)))),
      provenance = f(p.provenance)
    )

  /** `in` with every provenance of a record rewritten by the function of its global index (works
    * 0.., metadata 100.., source works 200.., persons 300.., signatures 400.., candidates 500..);
    * nested provenances of a record get the same rewrite as the record. Blocks, members and groups
    * are untouched (their provenance is cross-checked by the membership verifier).
    */
  private def varied(
      in: ReviewInputs,
      src: Int => PF,
      der: Int => PF,
      candSnapshot: Int => String => String = _ => s => s
  ): ReviewInputs =
    def re[T](xs: Vector[Loaded[T]], off: Int)(g: (T, Int) => T): Vector[Loaded[T]] =
      xs.zipWithIndex.map((l, i) => l.copy(value = g(l.value, off + i)))
    in.copy(
      works = re(in.works, 0)((w, i) => workP(w, src(i))),
      metadata = re(in.metadata, 100)((m, i) => m.copy(provenance = src(i)(m.provenance))),
      sourceWorks = re(in.sourceWorks, 200)((w, i) => sourceWorkP(w, src(i))),
      persons = re(in.persons, 300)((p, i) => personP(p, src(i))),
      signatures = re(in.signatures, 400)((s, i) => s.copy(provenance = der(i)(s.provenance))),
      candidates = re(in.candidates, 500)((c, i) =>
        c.copy(
          provenance = der(i)(c.provenance),
          datasetSnapshot = candSnapshot(i)(c.datasetSnapshot)
        )
      )
    )

  /** Writes the source run and the blocking run of `in`; returns both run directories. */
  private def writeInputs(in: ReviewInputs): Vector[Path] =
    val root = Files.createTempDirectory("et-share-runs")
    val s = writeRun(
      root,
      sourceRunId,
      Vector.empty,
      Map.empty,
      Vector(
        df("dblp-sparql-extract", "work", in.works.map(_.value)),
        df("dblp-sparql-extract", "dblp-work-metadata", in.metadata.map(_.value)),
        df("source-normalize", "source-work", in.sourceWorks.map(_.value)),
        df("source-normalize", "source-person", in.persons.map(_.value))
      )
    )
    val b = writeRun(
      root,
      blockingRunId,
      Vector(sourceRunId),
      blockingParams(data.maxBlockSize),
      Vector(
        df("candidate-signature", "candidate-signature", in.signatures.map(_.value)),
        df("blocking-level-1", "candidate-block", in.blocks.map(_.value)),
        df("blocking-level-1", "candidate-block-member", in.members.map(_.value)),
        df("blocking-level-2", "candidate-block", Vector.empty[CandidateBlock]),
        df("blocking-level-2", "candidate-block-member", Vector.empty[CandidateBlockMember]),
        df("blocking-level-3", "candidate-block", Vector.empty[CandidateBlock]),
        df("blocking-level-3", "candidate-block-member", Vector.empty[CandidateBlockMember]),
        df("exact-identifier", "exact-identifier-group", in.groups.map(_.value)),
        df("candidate-join", "match-candidate", in.candidates.map(_.value))
      )
    )
    Vector(s, b)

  // --- variety: distinct steps / versions, case-only snapshot and policy variants, list orders
  private def srcVariety(i: Int)(p: Provenance): Provenance =
    p.copy(
      step = if i % 3 == 0 then p.step else s"hadoop.et-extract.s$i",
      stepVersion = if i % 2 == 0 then p.stepVersion else s"0.1.$i",
      snapshot = p.snapshot.map(s => if i % 2 == 1 then s.toUpperCase else s)
    )

  private def derVariety(i: Int)(p: Provenance): Provenance =
    val ids: Vector[RunId] = (i % 4) match
      case 0 => Vector(sourceRunId, rid(7))
      case 1 => Vector(rid(7), sourceRunId)
      case 2 => Vector(sourceRunId, rid(1000 + i))
      case _ => Vector(sourceRunId)
    val policy: Option[String] = (i % 3) match
      case 0 => None
      case 1 => Some("pol-a")
      case _ => Some("POL-A")
    p.copy(
      step = if i % 2 == 0 then p.step else s"hadoop.candidate-blocking.d$i",
      inputRunIds = ids,
      policyVersion = policy
    )

  private lazy val variety: ReviewInputs =
    varied(base, srcVariety, derVariety, i => s => if i % 2 == 1 then s.toUpperCase else s)

  // --- bound: the DEFAULT MaxTotalChars is crossed inside the first signature's run-ID list
  private val boundIds: Vector[RunId] = (1 to 3400).toVector.map(k => rid(10000 + k))

  private def derBound(i: Int)(p: Provenance): Provenance =
    if i == 400 || i == 401 then p.copy(inputRunIds = sourceRunId +: boundIds)
    else if i == 500 then p.copy(inputRunIds = sourceRunId +: boundIds.take(20))
    else if i % 2 == 0 then p.copy(inputRunIds = Vector(sourceRunId, boundIds.head, boundIds.last))
    else p.copy(inputRunIds = Vector(boundIds.last, boundIds.head, sourceRunId))

  private lazy val bound: ReviewInputs = varied(base, _ => p => p, derBound)

  // --- length: steps of exactly MaxLength (128) and MaxLength + 1 characters
  private val step128 = "hadoop." + "a" * (MetadataPool.MaxLength - 7)
  private val step129 = "hadoop." + "a" * (MetadataPool.MaxLength - 6)
  private val version64 = "v" + "9" * 63

  private def srcLength(i: Int)(p: Provenance): Provenance = i match
    case 0 | 200 => p.copy(step = step128)
    case 1 | 201 => p.copy(step = step129)
    case 300     => p.copy(stepVersion = version64)
    case _       => p

  private lazy val lengthIn: ReviewInputs = varied(base, srcLength, _ => p => p)

  private lazy val baseDirs: Vector[Path] = writeInputs(base)
  private lazy val varietyDirs: Vector[Path] = writeInputs(variety)
  private lazy val boundDirs: Vector[Path] = writeInputs(bound)
  private lazy val lengthDirs: Vector[Path] = writeInputs(lengthIn)

  // ------------------------------------------------------------------ inspection helpers

  private def provenancesOf(in: ReviewInputs): Vector[Provenance] =
    def ex(e: ExternalIdentifier) = e.provenance
    val works = in.works.map(_.value).flatMap { w =>
      w.authors.flatMap(m => m.sourceAuthorIds.map(ex) :+ m.provenance) ++
        w.externalIds.map(ex) :+ w.provenance
    }
    val sourceWorks = in.sourceWorks.map(_.value).flatMap { w =>
      w.externalIds.map(ex) ++
        w.authors.flatMap(a => (a.sourceAuthorIds ++ a.affiliations).map(ex)) :+ w.provenance
    }
    val persons = in.persons.map(_.value).flatMap { p =>
      p.employments.flatMap(_.organizationId.toVector.map(ex)) :+ p.provenance
    }
    works ++ in.metadata.map(_.value.provenance) ++ sourceWorks ++ persons ++
      in.signatures.map(_.value.provenance) ++ in.blocks.map(_.value.provenance) ++
      in.members.map(_.value.provenance) ++ in.groups.map(_.value.provenance) ++
      in.candidates.map(_.value.provenance)

  /** Every string of the fields InputSharing documents as pooled, with repetitions. */
  private def pooledFieldStrings(in: ReviewInputs): Vector[String] =
    val prov = provenancesOf(in).flatMap { p =>
      Vector(p.runId.value, p.step, p.stepVersion) ++ p.inputRunIds.map(_.value) ++
        p.snapshot.toVector ++ p.policyVersion.toVector
    }
    val sigs = in.signatures.map(_.value).flatMap(s => Vector(s.blockingVersion, s.runId.value))
    val blocks = in.blocks.map(_.value).flatMap(k => Vector(k.blockingVersion, k.runId.value))
    val members = in.members.map(_.value).flatMap(m => Vector(m.blockingVersion, m.runId.value))
    val cands = in.candidates.map(_.value).flatMap { c =>
      Vector(c.blockingVersion, c.featureVersion, c.normalizeVersion, c.datasetSnapshot) :+
        c.runId.value
    }
    prov ++ sigs ++ blocks ++ members ++ cands

  /** High-cardinality strings that must never be pooled. */
  private def neverPooled(in: ReviewInputs): Vector[String] =
    val works = in.works.map(_.value).flatMap { w =>
      Vector(w.title, w.normalizedTitle, w.sourceRecordId.value, w.workId.value) ++
        w.authors.flatMap(m => Vector(m.name, m.normalizedName, m.mentionId.value))
    }
    val sw = in.sourceWorks.map(_.value).flatMap(w => Vector(w.title, w.sourceRecordId.value))
    val sigs = in.signatures.map(_.value).flatMap(s => Vector(s.ref.value, s.signatureDigest))
    val cands = in.candidates.map(_.value).flatMap(c => Vector(c.pairId.value) ++ c.blockKeys)
    val pointers = provenancesOf(in).flatMap(_.sourceRecordId.map(_.value).toVector)
    works ++ sw ++ sigs ++ cands ++ pointers

  private def encoded(in: ReviewInputs): Vector[String] =
    def enc[T](xs: Vector[Loaded[T]])(using RecordCodec[T]): Vector[String] =
      xs.map(l => right(Wire.encode(l.value)))
    enc(in.works) ++ enc(in.metadata) ++ enc(in.sourceWorks) ++ enc(in.persons) ++
      enc(in.signatures) ++ enc(in.blocks) ++ enc(in.members) ++ enc(in.groups) ++
      enc(in.candidates)

  /** The loaded values equal the written values of every dataset (exact strings and orders). */
  private def assertWritten(loaded: ReviewInputs, written: ReviewInputs, why: String): Unit =
    assertEquals(loaded.works.map(_.value), written.works.map(_.value), s"$why works")
    assertEquals(loaded.metadata.map(_.value), written.metadata.map(_.value), s"$why metadata")
    assertEquals(loaded.sourceWorks.map(_.value), written.sourceWorks.map(_.value), s"$why sw")
    assertEquals(loaded.persons.map(_.value), written.persons.map(_.value), s"$why persons")
    assertEquals(loaded.signatures.map(_.value), written.signatures.map(_.value), s"$why sigs")
    assertEquals(loaded.blocks.map(_.value), written.blocks.map(_.value), s"$why blocks")
    assertEquals(loaded.members.map(_.value), written.members.map(_.value), s"$why members")
    assertEquals(loaded.groups.map(_.value), written.groups.map(_.value), s"$why groups")
    assertEquals(loaded.candidates.map(_.value), written.candidates.map(_.value), s"$why cands")
    val lf = loaded.candidates.map(_.value.features.toVector)
    assertEquals(lf, written.candidates.map(_.value.features.toVector), s"$why feature order")

  /** Loads with sharing on (default) and off: equal values, origins, files and serialization. */
  private def assertLoadEqual(
      dirs: Vector[Path],
      written: ReviewInputs,
      why: String
  ): ReviewInputs =
    val on = ReviewInputs.load(dirs) match
      case Right(v) => v
      case Left(es) => fail(s"$why: load refused: ${es.take(10).mkString("; ")}")
    val off = right(ReviewInputs.load(dirs, MetadataPool.Disabled))
    assertEquals(on, off, s"$why: shared load != unshared load")
    assertEquals(on.files, off.files, s"$why: input files")
    assertEquals(encoded(on), encoded(off), s"$why: re-encoded records differ")
    assertEquals(pooledFieldStrings(on), pooledFieldStrings(off), s"$why: pooled field strings")
    assertWritten(on, written, why)
    on

  // ------------------------------------------------------------------ run helpers

  private val Disabled = MetadataPool.Disabled

  private val adversarialLimits: Vector[(String, MetadataPool.Limits)] = Vector(
    "default" -> MetadataPool.Default,
    "entries-1" -> MetadataPool.Limits(1, 128, 131072L, 16),
    "entries-5" -> MetadataPool.Limits(5, 128, 131072L, 16),
    "len-12-chars-60-list-1" -> MetadataPool.Limits(4096, 12, 60L, 1),
    "len-0-only" -> MetadataPool.Limits(4096, 0, 131072L, 16)
  )

  private def conf(kind: String): Path =
    policyFile(s"er-resolution-v1.p0r12.${kind.toLowerCase}.conf")

  private def argVec(
      kind: String,
      dirs: Vector[Path],
      out: Path,
      run: String,
      registry: Option[Path]
  ): Vector[String] =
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
      run,
      "--created-at",
      runCreatedAt,
      "--tree-state",
      "clean"
    ) ++ registry.toVector.flatMap(p => Vector("--issued-registry", p.toString)) ++
      dirs.map(_.toString)

  private def argsFor(
      kind: String,
      dirs: Vector[Path],
      run: String = erRun1,
      registry: Option[Path] = None
  ): RunResolution.Args =
    val out = Files.createTempDirectory("et-share-unused").resolve("never-written")
    right(RunResolution.parseArgs(argVec(kind, dirs, out, run, registry)))

  private def resolved(why: String, a: RunResolution.Args, limits: MetadataPool.Limits): RunOutput =
    RunResolution.resolve(a, Adjudicator.Unavailable, Vector.empty, limits) match
      case Right(o) => o
      case Left(es) => fail(s"$why: resolve refused: ${es.take(10).mkString("; ")}")

  private def assertSameOutput(why: String, on: RunOutput, off: RunOutput): Unit =
    assertEquals(on.files.map(_._1), off.files.map(_._1), s"$why: output file names or order")
    on.files.zip(off.files).foreach { case ((n, x), (_, y)) =>
      assert(java.util.Arrays.equals(x, y), s"$why: $n differs (${x.length} vs ${y.length} bytes)")
    }
    assertEquals(on.report, off.report, s"$why: run report")

  private def tree(dir: Path): Vector[(String, Vector[Byte])] =
    val s = Files.walk(dir)
    try
      s.iterator()
        .asScala
        .filter(Files.isRegularFile(_))
        .toVector
        .map(p => dir.relativize(p).toString -> Files.readAllBytes(p).toVector)
        .sortBy(_._1)
    finally s.close()

  private val offCache = mutable.Map.empty[String, RunOutput]

  private def offRun(name: String, kind: String, dirs: => Vector[Path]): RunOutput =
    offCache.getOrElseUpdate(
      s"$name/$kind",
      resolved(s"$name $kind off", argsFor(kind, dirs), Disabled)
    )

  private def allLimitsIdentical(name: String, dirs: => Vector[Path]): Unit =
    Vector("RESEARCHER", "WORK").foreach { kind =>
      val off = offRun(name, kind, dirs)
      assert(off.report.decisions.nonEmpty, s"precondition: $name $kind decided pairs")
      adversarialLimits.foreach { (label, lim) =>
        val on = resolved(s"$name $kind $label", argsFor(kind, dirs), lim)
        assertSameOutput(s"$name $kind $label", on, off)
      }
    }

  // ------------------------------------------------------------------ pool, exact default bounds

  test(
    "pool: exact DEFAULT bounds (131072 chars, 128-char strings, 4096 entries, 16-element lists)"
  ) {
    // characters: 1024 distinct strings of exactly MaxLength fill MaxTotalChars exactly
    val chars = MetadataPool(MetadataPool.Default)
    val big = (0 until 1024).map(i => f"$i%04d" + "x" * (MetadataPool.MaxLength - 4))
    assert(big.forall(_.length == MetadataPool.MaxLength))
    big.foreach(s => assert(chars.share(s) eq s))
    assertEquals(chars.retainedChars, MetadataPool.MaxTotalChars)
    assertEquals(chars.entries, 1024)
    val y1 = copyOf("y")
    assert(chars.share(y1) eq y1)
    val y2 = copyOf("y")
    assert(chars.share(y2) eq y2, "a 1-character value beyond MaxTotalChars must not be pooled")
    assertEquals(chars.share(y2), "y")
    // an empty string costs no characters: still admitted, then shared
    val e1 = copyOf("")
    assert(chars.share(e1) eq e1)
    val e2 = copyOf("")
    assert(!(e1 eq e2), "precondition: distinct empty-string instances")
    assert(chars.share(e2) eq e1, "an empty string is pooled at zero cost")
    assertEquals(chars.retainedChars, MetadataPool.MaxTotalChars)
    assert(
      chars.share(copyOf(big(1023))) eq big(1023),
      "values pooled before the bound stay shared"
    )
    // length: exactly MaxLength pooled, MaxLength + 1 passes through
    val len = MetadataPool(MetadataPool.Default)
    val at = "a" * MetadataPool.MaxLength
    val over = "b" * (MetadataPool.MaxLength + 1)
    assert(len.share(at) eq at)
    assert(len.share(copyOf(at)) eq at)
    val over2 = copyOf(over)
    assert(len.share(over) eq over)
    assert(len.share(over2) eq over2, "a value over MaxLength must not be pooled")
    assertEquals(len.pooledStrings, Vector(at))
    // entries: exactly MaxEntries short values, then refusal of strings AND run-ID lists
    val ent = MetadataPool(MetadataPool.Default)
    val firsts = (0 until MetadataPool.MaxEntries).map(i => copyOf(i.toString))
    firsts.foreach(s => assert(ent.share(s) eq s))
    assertEquals(ent.entries, MetadataPool.MaxEntries)
    val n1 = copyOf(MetadataPool.MaxEntries.toString)
    assert(ent.share(n1) eq n1)
    val n2 = copyOf(MetadataPool.MaxEntries.toString)
    assert(ent.share(n2) eq n2, "no entry beyond MaxEntries")
    assert(ent.share(copyOf("17")) eq firsts(17))
    val l1 = ent.shareRunIds(Vector(ridCopy(rid(1))))
    val l2 = ent.shareRunIds(Vector(ridCopy(rid(1))))
    assertEquals(l1, l2)
    assert(!(l1 eq l2), "no run-ID list is pooled beyond MaxEntries")
    assertEquals(ent.entries, MetadataPool.MaxEntries)
    // lists: exactly MaxListLength pooled, one more is not (elements still shared)
    val lists = MetadataPool(MetadataPool.Default)
    val ids16 = (1 to MetadataPool.MaxListLength).toVector.map(rid)
    val ids17 = (1 to MetadataPool.MaxListLength + 1).toVector.map(rid)
    val a16 = lists.shareRunIds(ids16.map(ridCopy))
    assert(lists.shareRunIds(ids16.map(ridCopy)) eq a16, "a 16-element list is pooled")
    val a17 = lists.shareRunIds(ids17.map(ridCopy))
    val b17 = lists.shareRunIds(ids17.map(ridCopy))
    assertEquals(b17, ids17)
    assert(!(a17 eq b17), "a 17-element list is not pooled")
    assert(a17.zip(b17).forall((x, z) => x.value eq z.value), "its elements are shared")
  }

  // ------------------------------------------------------------------ InputSharing, record level

  private def prov(
      step: String,
      stepVersion: String,
      snapshot: Option[String],
      policy: Option[String],
      ids: Vector[RunId]
  ): Provenance =
    Provenance(
      SourceType.SCHOLARCHAIN,
      snapshot = snapshot,
      inputRunIds = ids,
      step = step,
      stepVersion = stepVersion,
      policyVersion = policy,
      runId = erRunId
    )

  private def deepCopy(p: Provenance): Provenance =
    p.copy(
      snapshot = p.snapshot.map(copyOf),
      inputRunIds = p.inputRunIds.map(ridCopy),
      step = copyOf(p.step),
      stepVersion = copyOf(p.stepVersion),
      policyVersion = p.policyVersion.map(copyOf),
      runId = ridCopy(p.runId)
    )

  test("InputSharing: normalization, case-fold, whitespace and empty variants stay exact") {
    val variants = Vector(
      "café", // NFC
      "café", // NFD of the same text
      "Step",
      "step",
      "STEP",
      "straße",
      "strasse",
      "STRASSE",
      "K", // KELVIN SIGN (case-folds to k)
      "K",
      "k",
      "ﬁ", // LATIN SMALL LIGATURE FI (NFKC: fi)
      "fi",
      "ạ̈", // canonically equivalent mark orders
      "ạ̈",
      "x𝐀y", // a surrogate pair
      "",
      " ",
      "x",
      "x ",
      " x" // NO-BREAK SPACE
    )
    val n = variants.size
    val ps = variants.indices.toVector.map { i =>
      val v = variants(i)
      val w = variants((i + 1) % n)
      prov(v, w, Some(v), if i % 2 == 0 then Some(w) else None, Vector(rid(i + 1)))
    }
    val sh = InputSharing(MetadataPool(MetadataPool.Default))
    val first = ps.map(p => sh.provenance(deepCopy(p)))
    first.zip(ps).foreach { (r, p) =>
      assertEquals(r, p)
      assertEquals(ScholarJson.write(r), ScholarJson.write(p), s"serialization of ${p.step}")
      assertEquals(r.step.codePoints.toArray.toVector, p.step.codePoints.toArray.toVector)
    }
    // no two different values ever share one instance (each variant is its own instance)
    assertEquals(identities(first.map(_.step)), n, "steps merged")
    assertEquals(identities(first.flatMap(_.snapshot)), n, "snapshots merged")
    // a second pass with fresh copies resolves to exactly the first pass's instances
    val second = ps.map(p => sh.provenance(deepCopy(p)))
    second.zip(first).foreach { (b, a) =>
      assertEquals(b, a)
      assert(b.step eq a.step, s"equal step '${a.step}' not shared")
      assert(b.stepVersion eq a.stepVersion)
      assert(b.snapshot.get eq a.snapshot.get)
      assert(b.policyVersion.forall(x => x eq a.policyVersion.get))
      assert(b.inputRunIds eq a.inputRunIds, "equal run-ID lists share one instance")
    }
    // the step of a variant never resolves to the instance of a different variant
    for i <- 0 until n; j <- 0 until n if i != j do
      assert(!(second(i).step eq first(j).step), s"'${variants(i)}' shared with '${variants(j)}'")
  }

  test("InputSharing: run-ID lists of different orders are never merged; equal ones are") {
    val (a, b) = (rid(1), rid(2))
    def p(ids: Vector[RunId]) = prov("hadoop.candidate-blocking", "0.1.0", None, None, ids)
    val sh = InputSharing(MetadataPool(MetadataPool.Default))
    val ab = sh.provenance(p(Vector(a, b).map(ridCopy)))
    val ba = sh.provenance(p(Vector(b, a).map(ridCopy)))
    val ab2 = sh.provenance(p(Vector(a, b).map(ridCopy)))
    val aba = sh.provenance(p(Vector(a, b, a).map(ridCopy)))
    val aOnly = sh.provenance(p(Vector(a).map(ridCopy)))
    assertEquals(ab.inputRunIds, Vector(a, b))
    assertEquals(ba.inputRunIds, Vector(b, a))
    assertEquals(aba.inputRunIds, Vector(a, b, a), "duplicates and order kept")
    assertEquals(aOnly.inputRunIds, Vector(a))
    assert(ab2.inputRunIds eq ab.inputRunIds)
    assert(!(ba.inputRunIds eq ab.inputRunIds))
    assert(ba.inputRunIds(0).value eq ab.inputRunIds(1).value, "elements are shared")
    assert(aba.inputRunIds(2).value eq ab.inputRunIds(0).value)
    Vector(ab, ba, ab2, aba, aOnly).foreach { r =>
      assertEquals(ScholarJson.write(r), ScholarJson.write(p(r.inputRunIds)))
    }
    // the empty list stays the empty list
    val empty = prov("hadoop.x", "0.1.0", Some("s"), None, Vector.empty)
    assertEquals(sh.provenance(empty).inputRunIds, Vector.empty[RunId])
  }

  test("InputSharing.featureKeys: unknown and case-variant keys kept; order and map kind kept") {
    val allKeys = CandidateFeatures.ResearcherKeys ++ CandidateFeatures.WorkKeys
    def constant(k: String): Option[String] = allKeys.find(_ == k)
    val unknown = copyOf("zzz.unknown")
    val upper = copyOf("Name.jw")
    val spaced = copyOf("name.jw ")
    val empty = copyOf("")
    val f: Map[String, Double] = ListMap(
      unknown -> 1.0,
      copyOf("name.jw") -> 0.5,
      upper -> 0.25,
      copyOf("title.jw") -> 0.75,
      empty -> 0.0,
      spaced -> 2.0,
      copyOf("coauthor.jaccard") -> -0.0
    )
    val r = InputSharing.featureKeys(f)
    assertEquals(r.toVector, f.toVector, "keys, values and iteration order")
    assertEquals(r.getClass, f.getClass, "map kind")
    assert(
      java.lang.Double.doubleToRawLongBits(r("coauthor.jaccard")) ==
        java.lang.Double.doubleToRawLongBits(-0.0),
      "-0.0 kept"
    )
    r.keys.foreach { k =>
      constant(k) match
        case Some(c) => assert(k eq c, s"known key $k is not the core constant")
        case None    => assert(f.keys.exists(_ eq k), s"unknown key '$k' was replaced")
    }
    assert(constant("Name.jw").isEmpty && constant("name.jw ").isEmpty, "precondition")
    // a hash map of every researcher key (copies): same iteration order, constant keys
    val h: Map[String, Double] =
      CandidateFeatures.ResearcherKeys.toVector.zipWithIndex
        .map((k, i) => copyOf(k) -> i.toDouble)
        .toMap
    val hr = InputSharing.featureKeys(h)
    assertEquals(hr.toVector, h.toVector)
    hr.keys.foreach(k => assert(constant(k).exists(_ eq k)))
    // maps already made of constants, and empty maps, are returned as they are
    assert(InputSharing.featureKeys(hr) eq hr)
    val e = Map.empty[String, Double]
    assert(InputSharing.featureKeys(e) eq e)
    val onlyUnknown: Map[String, Double] = ListMap(copyOf("x.y") -> 1.0, copyOf("a.b") -> 2.0)
    assert(InputSharing.featureKeys(onlyUnknown) eq onlyUnknown)
  }

  // ------------------------------------------------------------------ loads

  test("variety fixture: shared load equals unshared load and the written values exactly") {
    val on = assertLoadEqual(varietyDirs, variety, "variety")
    val src = on.works.map(_.value.provenance) ++ on.sourceWorks.map(_.value.provenance)
    val snaps = src.flatMap(_.snapshot).toSet
    assert(snaps(ErKit.snapshot) && snaps(ErKit.snapshot.toUpperCase), s"case variants: $snaps")
    val lists = on.signatures.map(_.value.provenance.inputRunIds).toSet
    assert(lists(Vector(sourceRunId, rid(7))) && lists(Vector(rid(7), sourceRunId)), "orders")
    val pols = on.signatures.flatMap(_.value.provenance.policyVersion).toSet
    assertEquals(pols, Set("pol-a", "POL-A"))
    val cs = on.candidates.map(_.value.datasetSnapshot)
    assertEquals(cs, variety.candidates.map(_.value.datasetSnapshot))
  }

  test(
    "variety fixture: equal values share one instance, list orders stay apart, nothing else pooled"
  ) {
    val pool = MetadataPool(MetadataPool.Default)
    val in = PoolSeam.loadWith(varietyDirs, pool) match
      case Right(v) => v
      case Left(es) => fail(s"load refused: ${es.take(10).mkString("; ")}")
    assertWritten(in, variety, "variety (seam)")
    val pooled = pool.pooledStrings.toSet
    val strs = pooledFieldStrings(in)
    // within the default bounds every documented metadata value of this small input is pooled,
    // and nothing else is
    assertEquals(pooled, strs.toSet, "pooled set != documented metadata fields")
    strs.groupBy(identity).foreach { (v, occ) =>
      assert(occ.forall(_ eq occ.head), s"'$v': ${identities(occ)} instances for one pooled value")
    }
    neverPooled(in).foreach(s => assert(!pooled(s), s"high-cardinality '$s' was pooled"))
    // run-ID lists: one instance per equal list, never across different orders
    val lists = provenancesOf(in).map(_.inputRunIds).filter(l => l.nonEmpty && l.size <= 16)
    val byValue = lists.groupBy(identity)
    byValue.foreach((v, occ) => assert(occ.forall(_ eq occ.head), s"list $v not shared"))
    val ab = byValue(Vector(sourceRunId, rid(7))).head
    val ba = byValue(Vector(rid(7), sourceRunId)).head
    assert(!(ab eq ba))
    assert(ab(0).value eq ba(1).value, "the elements of both orders are one instance each")
    assertEquals(pool.entries, pooled.size + byValue.size, "entries = strings + distinct lists")
    assert(pool.retainedChars == pooled.iterator.map(_.length.toLong).sum)
  }

  test(
    "bound fixture: DEFAULT MaxTotalChars crossed mid-load; pooled/passthrough mix stays exact"
  ) {
    assertLoadEqual(boundDirs, bound, "bound")
    val pool = MetadataPool(MetadataPool.Default)
    val in = right(PoolSeam.loadWith(boundDirs, pool))
    assertWritten(in, bound, "bound (seam)")
    assert(pool.retainedChars <= MetadataPool.MaxTotalChars, pool.retainedChars.toString)
    assert(
      MetadataPool.MaxTotalChars - pool.retainedChars < 40,
      s"the character bound was not reached: ${pool.retainedChars}"
    )
    assert(pool.entries < MetadataPool.MaxEntries)
    val pooled = pool.pooledStrings.toSet
    val flags = boundIds.map(r => pooled(r.value))
    val prefix = flags.takeWhile(identity).size
    assert(flags.drop(prefix).forall(!_), "pooled run IDs are exactly a prefix of the first list")
    assert(prefix > 3000 && prefix < boundIds.size, s"pooled prefix $prefix")
    // every occurrence of a pooled value is its one instance; a passthrough value keeps its
    // separately decoded instances (the bounded pool never grows past the bound)
    val strs = pooledFieldStrings(in)
    val occ = strs.groupBy(identity)
    occ.foreach((v, xs) => if pooled(v) then assert(xs.forall(_ eq xs.head), s"'$v' not shared"))
    val last = occ(boundIds.last.value)
    assert(last.size >= 3, last.size.toString)
    assert(identities(last) > 1, "a value beyond the bound must pass through unpooled")
    assert(occ(boundIds.head.value).forall(_ eq occ(boundIds.head.value).head))
    // the 3401-element lists are equal in value to what was written, in order
    val big = in.signatures.take(2).map(_.value.provenance.inputRunIds)
    big.foreach(l => assertEquals(l, sourceRunId +: boundIds))
    assert(!(big(0) eq big(1)), "a list over MaxListLength is not pooled")
  }

  test("length fixture: a step of exactly MaxLength is pooled, MaxLength + 1 passes through") {
    assertLoadEqual(lengthDirs, lengthIn, "length")
    val pool = MetadataPool(MetadataPool.Default)
    val in = right(PoolSeam.loadWith(lengthDirs, pool))
    val pooled = pool.pooledStrings.toSet
    assert(pooled(step128), "a 128-character step must be pooled")
    assert(!pooled(step129), "a 129-character step must not be pooled")
    assert(pooled(version64))
    val steps = provenancesOf(in).map(_.step)
    val s128 = steps.filter(_ == step128)
    val s129 = steps.filter(_ == step129)
    assert(s128.size >= 2 && s129.size >= 2, s"${s128.size} ${s129.size}")
    assert(s128.forall(_ eq s128.head))
    assert(identities(s129) > 1, "a 129-character step must pass through as decoded")
  }

  // ------------------------------------------------------------------ full runs

  test("base fixture, both kinds: every sharing bound gives the disabled run's exact bytes") {
    allLimitsIdentical("base", baseDirs)
    // the comparison is meaningful only if a repeated disabled run is itself identical
    val again = resolved("base RESEARCHER off again", argsFor("RESEARCHER", baseDirs), Disabled)
    assertSameOutput("base RESEARCHER off twice", again, offRun("base", "RESEARCHER", baseDirs))
  }

  test("variety fixture, both kinds: every sharing bound gives the disabled run's exact bytes") {
    allLimitsIdentical("variety", varietyDirs)
  }

  test("bound fixture, both kinds: every sharing bound gives the disabled run's exact bytes") {
    allLimitsIdentical("bound", boundDirs)
    Vector("RESEARCHER", "WORK").foreach { kind =>
      val mid = MetadataPool.Limits(50, 128, MetadataPool.MaxTotalChars, 16)
      val on = resolved(s"bound $kind entries-50", argsFor(kind, boundDirs), mid)
      assertSameOutput(s"bound $kind entries-50", on, offRun("bound", kind, boundDirs))
    }
  }

  test("length fixture, both kinds: default sharing gives the disabled run's exact bytes") {
    Vector("RESEARCHER", "WORK").foreach { kind =>
      val on = resolved(s"length $kind", argsFor(kind, lengthDirs), MetadataPool.Default)
      assertSameOutput(s"length $kind", on, offRun("length", kind, lengthDirs))
    }
  }

  test("RunResolution.run (production defaults) writes exactly the files of the disabled run") {
    Vector("RESEARCHER", "WORK").foreach { kind =>
      val out = Files.createTempDirectory("et-share-run").resolve("out")
      RunResolution.run(argVec(kind, varietyDirs, out, erRun1, None)) match
        case Left(es) => fail(s"$kind run refused: ${es.take(10).mkString("; ")}")
        case Right(_) => ()
      val off = offRun("variety", kind, varietyDirs)
      val ref = Files.createTempDirectory("et-share-ref").resolve("out")
      right(BuildReviewQueue.writeFiles(ref, off.files))
      val got = tree(out)
      val want = tree(ref)
      assertEquals(got.map(_._1), want.map(_._1), s"$kind: written file set")
      got.zip(want).foreach { case ((n, x), (_, y)) =>
        assert(x == y, s"$kind: $n differs on disk")
      }
    }
  }

  test("registry carry-forward: every sharing combination of both runs gives identical bytes") {
    val issuedName = RunOutputs.part("issued-researcher-id")
    def issued(o: RunOutput): Array[Byte] =
      o.files.find(_._1 == issuedName).map(_._2).getOrElse(fail(s"no $issuedName"))
    val firstOn = resolved("first on", argsFor("RESEARCHER", varietyDirs), MetadataPool.Default)
    val firstOff = offRun("variety", "RESEARCHER", varietyDirs)
    assertSameOutput("first run", firstOn, firstOff)
    assert(issued(firstOn).nonEmpty, "precondition: the first run issued researcher IDs")
    def registry(b: Array[Byte]): Path =
      val p = Files.createTempFile("et-share-registry", ".jsonl")
      Files.write(p, b)
      p
    val regs =
      Vector("from-on" -> registry(issued(firstOn)), "from-off" -> registry(issued(firstOff)))
    val lims = Vector(
      "off" -> Disabled,
      "default" -> MetadataPool.Default,
      "entries-3" -> MetadataPool.Limits(3, 128, 131072L, 16)
    )
    val outs = for
      (rn, reg) <- regs
      (ln, lim) <- lims
    yield s"$rn/$ln" -> resolved(
      s"second $rn $ln",
      argsFor("RESEARCHER", varietyDirs, erRun2, Some(reg)),
      lim
    )
    val (_, ref) = outs.head
    assert(issued(ref).nonEmpty)
    outs.tail.foreach((n, o) => assertSameOutput(s"second run $n", o, ref))
  }

  test("consecutive invocations in one JVM: fresh pool per load, no state carried between runs") {
    val p1 = MetadataPool(MetadataPool.Default)
    val a = right(PoolSeam.loadWith(baseDirs, p1))
    val pv = MetadataPool(MetadataPool.Default)
    assert(PoolSeam.loadWith(boundDirs, pv).isRight)
    assert(pv.entries > p1.entries, "precondition: the load in between pooled other values")
    val p2 = MetadataPool(MetadataPool.Default)
    val b = right(PoolSeam.loadWith(baseDirs, p2))
    assertEquals(a, b)
    assertEquals(p2.entries, p1.entries, "a later load pooled a different number of values")
    assertEquals(p2.pooledStrings.toSet, p1.pooledStrings.toSet)
    assertEquals(p2.retainedChars, p1.retainedChars)
    // provenance run IDs and steps: equal values, but never an instance of an earlier load
    val ra = provenancesOf(a).flatMap(p => Vector(p.runId.value, p.step))
    val rb = provenancesOf(b).flatMap(p => Vector(p.runId.value, p.step))
    assertEquals(ra, rb)
    ra.zip(rb).foreach((x, y) => assert(!(x eq y), s"instance of '$x' leaked between loads"))
    // full runs: base, then a different (bound-crossing) fixture, then base again
    val r1 = resolved("base 1", argsFor("RESEARCHER", baseDirs), MetadataPool.Default)
    val between = resolved("bound between", argsFor("RESEARCHER", boundDirs), MetadataPool.Default)
    assert(between.files.nonEmpty)
    val r2 = resolved("base 2", argsFor("RESEARCHER", baseDirs), MetadataPool.Default)
    assertSameOutput("base before vs after another invocation", r2, r1)
    assertSameOutput("base vs disabled", r2, offRun("base", "RESEARCHER", baseDirs))
  }
