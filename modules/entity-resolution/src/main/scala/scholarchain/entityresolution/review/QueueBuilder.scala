package scholarchain.entityresolution.review

import java.nio.charset.StandardCharsets.UTF_8

import scholarchain.core.blocking.*
import scholarchain.core.enums.IdentifierScheme
import scholarchain.core.id.{CodePointOrder, Hashing, StableRef}
import scholarchain.core.json.ScholarJson
import scholarchain.core.model.*
import scholarchain.core.validation.SourceText
import scholarchain.entityresolution.io.{DblpRoute, Loaded, Origin}

/** The bytes of every output file of one queue build, in writing order. */
final case class QueueOutput(files: Vector[(String, Array[Byte])], manifest: QueueManifest)

/** One eligible pair of the universe, before sampling. */
final case class UniversePair(
    kind: CandidateEntityKind,
    pairId: CandidatePairId,
    a: CandidateSignature,
    b: CandidateSignature,
    generatedBy: GeneratedBy,
    candidate: Option[Loaded[MatchCandidate]],
    identifierGroupKeys: Vector[String]
)

/** Deterministic, pure review-queue builder (SPEC.md section 13). Same inputs, same bytes. */
object QueueBuilder:

  /** Total cap per stratum over both splits (`None`: every available pair). Fixed with the queue
    * version, before any label exists.
    */
  val Caps: Map[Stratum, Option[Int]] = Map(
    Stratum.R_ID_CONFLICT_BLOCKED -> None,
    Stratum.R_BLOCKED_CANDIDATE -> None,
    Stratum.R_ID_CONFLICT_OTHER -> Some(30),
    Stratum.R_EXACT_ID -> Some(80),
    Stratum.R_SAME_WORK_OTHER_POSITION -> Some(45),
    Stratum.R_SAME_FAMILY_NOT_BLOCKED -> Some(25),
    Stratum.R_SIMILAR_NAME_NOT_BLOCKED -> Some(25),
    Stratum.R_RANDOM -> Some(40),
    Stratum.W_ID_CONFLICT_BLOCKED -> None,
    Stratum.W_BLOCKED_CANDIDATE -> None,
    Stratum.W_ID_CONFLICT_OTHER -> Some(15),
    Stratum.W_EXACT_ID -> Some(40),
    Stratum.W_SIMILAR_TITLE_NOT_BLOCKED -> Some(35),
    Stratum.W_RANDOM -> Some(55)
  )

  /** The held-out part of a total cap: round(cap * 2/5); calibration gets the rest. */
  def splitCap(cap: Option[Int], split: ReviewSplit): Option[Int] =
    cap.map { c =>
      val held = (c * QueueDesign.HeldOutNumerator * 2 + QueueDesign.HeldOutDenominator) /
        (QueueDesign.HeldOutDenominator * 2)
      if split == ReviewSplit.HELD_OUT then held else c - held
    }

  val Blinding: String =
    "The CSV files a reviewer sees contain only source context and blank label columns: no " +
      "feature, score, prediction, decision, stratum, generator (generatedBy, block keys, " +
      "identifier-group keys) or split-unit column; rows are ordered by reviewPairId (a hash), " +
      "never by stratum. The JSONL keeps stratum and generator for evaluation only."

  private def flag(f: Map[String, Double], k: String): Boolean = f.get(k).contains(1.0)
  private def at(f: Map[String, Double], k: String): Double = f.getOrElse(k, 0.0)

  /** The stratum of a pair (first match in priority order). Thresholds here are SAMPLING
    * definitions fixed before labels, not match thresholds.
    */
  def stratumOf(p: UniversePair, f: Map[String, Double]): Stratum =
    val mc = p.candidate.nonEmpty
    val ids = p.identifierGroupKeys.nonEmpty
    p.kind match
      case CandidateEntityKind.RESEARCHER =>
        val conflict = flag(f, "id.orcid.conflict") || flag(f, "id.dblpPid.conflict")
        val family = flag(f, "name.familyEqual")
        if mc && conflict then Stratum.R_ID_CONFLICT_BLOCKED
        else if mc then Stratum.R_BLOCKED_CANDIDATE
        else if conflict && (ids || family || at(f, "name.jw") >= 0.85) then
          Stratum.R_ID_CONFLICT_OTHER
        else if ids then Stratum.R_EXACT_ID
        else if flag(f, "work.doiEqual") && f.get("position.absDiff").exists(_ > 0) then
          Stratum.R_SAME_WORK_OTHER_POSITION
        else if family then Stratum.R_SAME_FAMILY_NOT_BLOCKED
        else if at(f, "name.jw") >= 0.80 || at(f, "name.tokenJaccard") >= 0.5 then
          Stratum.R_SIMILAR_NAME_NOT_BLOCKED
        else Stratum.R_RANDOM
      case CandidateEntityKind.WORK =>
        val conflict = flag(f, "doi.conflict") || flag(f, "arxiv.conflict")
        if mc && conflict then Stratum.W_ID_CONFLICT_BLOCKED
        else if mc then Stratum.W_BLOCKED_CANDIDATE
        else if conflict && (ids || at(f, "title.tokenJaccard") >= 0.5) then
          Stratum.W_ID_CONFLICT_OTHER
        else if ids then Stratum.W_EXACT_ID
        else if at(f, "title.tokenJaccard") >= 0.1 || at(f, "title.jw") >= 0.75 then
          Stratum.W_SIMILAR_TITLE_NOT_BLOCKED
        else Stratum.W_RANDOM

  def generatedBy(mc: Boolean, ids: Boolean): GeneratedBy = (mc, ids) match
    case (true, true)   => GeneratedBy.MATCH_CANDIDATE_AND_IDENTIFIER_GROUP
    case (true, false)  => GeneratedBy.MATCH_CANDIDATE
    case (false, true)  => GeneratedBy.IDENTIFIER_GROUP
    case (false, false) => GeneratedBy.NOT_GENERATED

  /** Runs every fail-closed check, then builds the queue. Duplicate input keys (p0r7, ER-8 m1) are
    * rejected first, before any keyed map is built.
    */
  def build(in: ReviewInputs): Either[Vector[String], QueueOutput] =
    InputChecks.uniqueKeys(in) match
      case Vector() => buildUnique(in)
      case dups     => Left(dups)

  private def buildUnique(in: ReviewInputs): Either[Vector[String], QueueOutput] =
    VerifiedMembership.verify(in.blocks, in.members).flatMap { vm =>
      val sigs = InputChecks.uniqueMap(
        "candidate-signature/candidate-signature",
        "ref",
        in.signatures
      )(_.value.ref.value)(_.value)
      val checks = InputChecks.versions(in) ++ InputChecks.signaturesMatchSources(in) ++
        InputChecks.candidates(in, sigs) ++ InputChecks.groups(in, vm)
      if checks.nonEmpty then Left(checks) else Right(assemble(in, vm))
    }

  private def sortedRefs(xs: Iterable[String]): Vector[String] =
    xs.toVector.distinct.sorted(using CodePointOrder.ordering)

  private def assemble(
      in: ReviewInputs,
      vm: VerifiedMembership
  ): QueueOutput =
    val idBlocks = vm.blocks.values
      .filter(_.status == BlockStatus.IDENTIFIER_GROUP)
      .toVector
      .sortBy(_.renderedKey)(using CodePointOrder.ordering)
    val idKeysOf: Map[String, Vector[String]] = idBlocks
      .flatMap(k => vm.members(k.blockId).map(r => r.value -> k.renderedKey))
      .groupMap(_._1)(_._2)
      .view
      .mapValues(sortedRefs)
      .toMap
    val units = SplitUnits.assign(in, vm, idBlocks)
    val mcs = InputChecks.uniqueMap("candidate-join/match-candidate", "pairId", in.candidates)(
      _.value.pairId.value
    )(identity)

    val universe = Vector.newBuilder[UniversePair]
    def enumerate(kind: CandidateEntityKind, side: Vector[CandidateSignature]): Unit =
      val ordered = side.sortBy(_.ref.value)(using CodePointOrder.ordering)
      for
        i <- ordered.indices
        j <- (i + 1) until ordered.size
      do
        val a = ordered(i)
        val b = ordered(j)
        val eligible = (a.researcher, b.researcher, a.work, b.work) match
          case (Some(x), Some(y), _, _) => Blocking.eligibleResearcher(x, y)
          case (_, _, Some(x), Some(y)) => Blocking.eligibleWork(x, y)
          case _                        => false
        if eligible then
          val pid = CandidatePairId.of(kind, a.ref, b.ref)
          val shared = idKeysOf
            .getOrElse(a.ref.value, Vector.empty)
            .intersect(idKeysOf.getOrElse(b.ref.value, Vector.empty))
          val mc = mcs.get(pid.value)
          universe += UniversePair(
            kind,
            pid,
            a,
            b,
            generatedBy(mc.nonEmpty, shared.nonEmpty),
            mc,
            shared
          )
    val all = in.signatures.map(_.value)
    enumerate(CandidateEntityKind.RESEARCHER, all.filter(_.researcher.nonEmpty))
    enumerate(CandidateEntityKind.WORK, all.filter(_.work.nonEmpty))
    val pairs = universe.result()

    val splitOf = units.splitOfRef
    val (sameSplit, crossSplit) =
      pairs.partition(p => splitOf(p.a.ref.value) == splitOf(p.b.ref.value))
    val universeCounts = for
      kind <- CandidateEntityKind.values.toVector
      g <- GeneratedBy.values.toVector
    yield UniverseCount(
      kind,
      g,
      pairs.count(p => p.kind == kind && p.generatedBy == g),
      crossSplit.count(p => p.kind == kind && p.generatedBy == g)
    )

    val classified = sameSplit.map { p =>
      val f = Features.of(p.a, p.b, in.coauthorContextMaxTeamSize).getOrElse(Map.empty)
      (p, stratumOf(p, f), splitOf(p.a.ref.value))
    }
    def sampleKey(s: Stratum, p: UniversePair) =
      Hashing.digest("er-review-sample", QueueDesign.SampleSeed, s.toString, p.pairId.value)
    val strataCounts = Vector.newBuilder[StratumCount]
    val selected = Vector.newBuilder[(UniversePair, Stratum, ReviewSplit)]
    for
      s <- Stratum.values.toVector
      split <- ReviewSplit.values.toVector
    do
      val pool = classified.filter((_, st, sp) => st == s && sp == split).map(_._1)
      val cap = splitCap(Caps(s), split)
      val chosen = pool.sortBy(p => sampleKey(s, p)).take(cap.getOrElse(pool.size))
      strataCounts += StratumCount(s.kind, s, split, pool.size, cap, chosen.size)
      selected ++= chosen.map(p => (p, s, split))

    val inputSetDigest = InputDigest.of(in.files)
    val inputRunIds = sortedRefs(Vector(in.sourceRun.runId.value, in.blockingRun.runId.value))
    val snapshot =
      in.candidates.headOption
        .map(_.value.datasetSnapshot)
        .orElse(
          in.works.headOption.flatMap(_.value.provenance.snapshot)
        )
        .getOrElse("unknown")
    val ctx = Contexts(in)
    val records = selected
      .result()
      .map { (p, s, split) =>
        val (sideA, originsA) = ctx.side(p.a)
        val (sideB, originsB) = ctx.side(p.b)
        ReviewPair(
          schemaVersion = QueueDesign.PairSchema,
          queueVersion = QueueDesign.QueueVersion,
          reviewPairId = p.pairId.value,
          entityKind = p.kind,
          split = split,
          splitUnit = units.unitOfRef(p.a.ref.value),
          stratum = s,
          generatedBy = p.generatedBy,
          blockKeys = p.candidate.map(_.value.blockKeys).getOrElse(Vector.empty),
          identifierGroupKeys = p.identifierGroupKeys,
          refA = p.a.ref.value,
          refB = p.b.ref.value,
          refKindA = sideA.refKind,
          refKindB = sideB.refKind,
          sourceRecordIdA = sideA.sourceRecordId,
          sourceRecordIdB = sideB.sourceRecordId,
          signatureDigestA = p.a.signatureDigest,
          signatureDigestB = p.b.signatureDigest,
          sideA = sideA,
          sideB = sideB,
          datasetSnapshot = snapshot,
          inputRunIds = inputRunIds,
          inputSetDigest = inputSetDigest,
          evidence = originsA ++ originsB ++ p.candidate.map(_.origin).toVector
        )
      }
      .sortBy(_.reviewPairId)(using CodePointOrder.ordering)

    val queueBytes = records.map(r => ScholarJson.write(r) + "\n").mkString.getBytes(UTF_8)
    val calibration = ReviewCsv.render(records.filter(_.split == ReviewSplit.CALIBRATION))
    val heldOut = ReviewCsv.render(records.filter(_.split == ReviewSplit.HELD_OUT))
    val outputs = Vector(
      OutputFile(QueueDesign.QueueFile, Hashing.sha256Hex(queueBytes), records.size),
      OutputFile(
        QueueDesign.CalibrationCsv,
        Hashing.sha256Hex(calibration),
        records.count(_.split == ReviewSplit.CALIBRATION)
      ),
      OutputFile(
        QueueDesign.HeldOutCsv,
        Hashing.sha256Hex(heldOut),
        records.count(_.split == ReviewSplit.HELD_OUT)
      )
    )
    val cells = for
      kind <- CandidateEntityKind.values.toVector
      s <- Stratum.values.toVector.filter(_.kind == kind)
      split <- ReviewSplit.values.toVector
      g <- GeneratedBy.values.toVector
      n = records.count(r =>
        r.entityKind == kind && r.stratum == s && r.split == split && r.generatedBy == g
      )
      if n > 0
    yield CellCount(kind, s, split, g, n)
    val counts = strataCounts.result()
    val empty =
      Stratum.values.toVector.filter(s => counts.filter(_.stratum == s).forall(_.available == 0))
    val notes =
      empty.map(s =>
        s"stratum $s: no eligible same-split pair in the input data (${s.description})"
      ) ++
        Vector(
          "universe: every pair of signatures that blocking-v1 eligibility admits (at least one " +
            "DBLP side; two mentions of one DBLP work excluded; source-only pairs excluded)",
          "pairs whose sides fall in different split units' splits are excluded from the queue " +
            "(universe.crossSplitExcluded), so no ref or underlying work is in both splits"
        )
    val manifest = QueueManifest(
      schemaVersion = QueueDesign.ManifestSchema,
      queueVersion = QueueDesign.QueueVersion,
      builderVersion = QueueDesign.BuilderVersion,
      blockingVersion = Blocking.Version,
      featureVersion = CandidateFeatures.Version,
      splitSeed = QueueDesign.SplitSeed,
      sampleSeed = QueueDesign.SampleSeed,
      heldOutShare = s"${QueueDesign.HeldOutNumerator}/${QueueDesign.HeldOutDenominator}",
      blinding = Blinding,
      datasetSnapshot = snapshot,
      inputRuns = Vector(in.sourceRun, in.blockingRun).map(r =>
        InputRunInfo(
          r.runId.value,
          r.manifest.step,
          r.manifest.stepVersion,
          r.manifest.parentRunIds.map(_.value),
          r.manifestSha256
        )
      ),
      inputFiles = in.files,
      inputSetDigest = inputSetDigest,
      verifiedBlocks = vm.blocks.size,
      verifiedMembers = vm.memberCount,
      units = units.info,
      universe = universeCounts,
      strata = counts,
      cells = cells,
      notes = notes,
      outputs = outputs
    )
    val manifestBytes = (ScholarJson.write(manifest, indent = 2) + "\n").getBytes(UTF_8)
    QueueOutput(
      Vector(
        QueueDesign.QueueFile -> queueBytes,
        QueueDesign.CalibrationCsv -> calibration,
        QueueDesign.HeldOutCsv -> heldOut,
        QueueDesign.ManifestFile -> manifestBytes
      ),
      manifest
    )

/** `digest("er-review-inputs", "<runId> <path> <sha256>"...)` over the sorted input files. */
object InputDigest:
  def of(files: Vector[scholarchain.entityresolution.io.InputFile]): String =
    Hashing.digest(
      "er-review-inputs",
      files
        .map(f => s"${f.runId} ${f.path} ${f.sha256}")
        .sorted(using CodePointOrder.ordering)*
    )

/** Split units (SPEC.md section 13.3): connected components over refs and underlying works, linked
  * by every identity evidence edge the inputs carry. Assigned to splits BEFORE any pair is sampled,
  * in seeded hash order, held-out first-fit up to 2/5 of the ref weight.
  */
final case class SplitUnits(
    splitOfRef: Map[String, ReviewSplit],
    unitOfRef: Map[String, String],
    info: Vector[SplitUnitInfo]
)

object SplitUnits:
  private final class UnionFind:
    private val parent = scala.collection.mutable.Map.empty[String, String]
    def find(x: String): String =
      val p = parent.getOrElseUpdate(x, x)
      if p == x then x
      else
        val r = find(p)
        parent.update(x, r)
        r
    def union(a: String, b: String): Unit =
      val ra = find(a)
      val rb = find(b)
      if ra != rb then
        if CodePointOrder.compare(ra, rb) < 0 then parent.update(rb, ra) else parent.update(ra, rb)
    def nodes: Vector[String] = parent.keys.toVector

  def assign(
      in: ReviewInputs,
      vm: VerifiedMembership,
      idBlocks: Vector[CandidateBlock]
  ): SplitUnits =
    val uf = UnionFind()
    val sigs = in.signatures.map(_.value)
    sigs.foreach { s =>
      uf.find(s.ref.value)
      s.researcher.flatMap(_.workRef).foreach(w => uf.union(s.ref.value, w.value))
    }
    // verified identifier groups (complete membership), every scheme
    idBlocks.foreach { k =>
      val ms = vm.members(k.blockId).map(_.value)
      ms.drop(1).foreach(m => uf.union(ms.head, m))
    }
    // listed members of exact-identifier groups (consistency with blocks is checked separately)
    in.groups.foreach { g =>
      val ms = g.value.members.map(_.value)
      ms.drop(1).foreach(m => uf.union(ms.head, m))
    }
    // an ORCID person claims works by DOI
    val worksByDoi = sigs
      .flatMap(s => s.work.toVector.flatMap(w => w.dois.map(_ -> s.ref.value)))
      .groupMap(_._1)(_._2)
    sigs.foreach { s =>
      s.researcher.foreach { r =>
        r.claimedWorkDois.foreach(d =>
          worksByDoi.getOrElse(d, Vector.empty).foreach(w => uf.union(s.ref.value, w))
        )
      }
    }
    val refSet = sigs.map(_.ref.value).toSet
    val byRoot = uf.nodes.groupBy(uf.find)
    val units = byRoot.toVector
      .map { (root, nodes) =>
        val unitId = "unit:v1:" + Hashing.digest("er-review-unit", root)
        (root, unitId, nodes.count(refSet), nodes.size)
      }
      .sortBy((root, _, _, _) => Hashing.digest("er-review-split", QueueDesign.SplitSeed, root))
    val total = units.map(_._3).sum
    var held = 0
    val assigned = units.map { (root, unitId, refs, nodes) =>
      val fits = (held + refs) * QueueDesign.HeldOutDenominator <=
        total * QueueDesign.HeldOutNumerator
      val split = if fits && refs > 0 then ReviewSplit.HELD_OUT else ReviewSplit.CALIBRATION
      if split == ReviewSplit.HELD_OUT then held += refs
      (root, unitId, refs, nodes, split)
    }
    val rootSplit = assigned.map(u => u._1 -> u._5).toMap
    val rootUnit = assigned.map(u => u._1 -> u._2).toMap
    SplitUnits(
      refSet.map(r => r -> rootSplit(uf.find(r))).toMap,
      refSet.map(r => r -> rootUnit(uf.find(r))).toMap,
      assigned
        .map((_, unitId, refs, nodes, split) => SplitUnitInfo(unitId, split, refs, nodes))
        .sortBy(_.unitId)(using CodePointOrder.ordering)
    )

/** Source context of each side, from the validated source records. */
final class Contexts(in: ReviewInputs):
  // p0r7 (ER-8, m1): keys are unique (InputChecks.uniqueKeys ran before any Contexts is built);
  // uniqueMap throws rather than silently keeping one of duplicate rows
  private val works =
    InputChecks.uniqueMap(in.dblpRoute.label(DblpRoute.Work), "workId", in.works)(
      _.value.workId.value
    )(identity)
  private val meta =
    InputChecks.uniqueMap(in.dblpRoute.label(DblpRoute.Metadata), "workId", in.metadata)(
      _.value.workId.value
    )(identity)
  private val sourceWorks =
    InputChecks.uniqueMap("source-normalize/source-work", "sourceRecordId", in.sourceWorks)(
      _.value.sourceRecordId.value
    )(identity)
  private val persons =
    InputChecks.uniqueMap(
      "source-normalize/source-person",
      "ref",
      in.persons.filter(_.value.ref.nonEmpty)
    )(_.value.ref.fold("")(_.value))(identity)
  private val sigOrigin =
    InputChecks.uniqueMap("candidate-signature/candidate-signature", "ref", in.signatures)(
      _.value.ref.value
    )(_.origin)

  private def text(t: SourceText): String = t.value.getOrElse(s"${t.raw} [invalid]")
  private def ids(xs: Vector[ExternalIdentifier], scheme: IdentifierScheme): Vector[String] =
    xs.filter(_.scheme == scheme).map(e => e.normalized.getOrElse(s"${e.raw} [invalid]")).distinct

  private def native(id: String): String = id.substring(id.indexOf(':') + 1)

  private def blank(ref: StableRef, kind: RefKind, source: String, record: String) =
    SideContext(
      ref = ref.value,
      refKind = kind,
      source = source,
      sourceRecordId = record,
      displayNames = Vector.empty,
      coauthors = Vector.empty,
      authors = Vector.empty,
      arxivIds = Vector.empty,
      orcids = Vector.empty,
      openalexIds = Vector.empty,
      dblpPids = Vector.empty,
      affiliations = Vector.empty,
      claimedWorkDois = Vector.empty,
      urls = Vector.empty
    )

  private def dblpWork(c: SideContext, w: WorkRecord): SideContext =
    val m = meta.get(w.workId.value).map(_.value)
    c.copy(
      workRecordId = Some(w.workId.value),
      workTitle = Some(w.title),
      workYear = w.year.map(_.raw),
      venue = m.flatMap(_.venueText),
      doi = w.doi.map(text),
      arxivIds = w.arxivId.map(text).toVector,
      dblpKey = Some(native(w.workId.value)),
      urls = m.toVector.flatMap(x => x.ee ++ x.urls)
    )

  private def sourceWork(c: SideContext, w: SourceWork): SideContext =
    c.copy(
      workRecordId = Some(w.sourceRecordId.value),
      workTitle = Some(w.title),
      workYear = w.year.map(_.raw),
      venue = w.venueText,
      doi = w.doi.map(text),
      arxivIds = ids(w.externalIds, IdentifierScheme.ARXIV)
    )

  /** The context of one signature's ref and the origins of every line it was taken from. */
  def side(s: CandidateSignature): (SideContext, Vector[Origin]) =
    val sig = sigOrigin.get(s.ref.value).toVector
    (s.researcher, s.work) match
      case (Some(r), _) => researcher(r, sig)
      case (_, Some(w)) => work(w, sig)
      case _            => (blank(s.ref, RefKind.DBLP_MENTION, "?", "?"), sig)

  private def researcher(r: ResearcherSignature, sig: Vector[Origin]) =
    val base = blank(r.ref, r.refKind, "", r.sourceRecordId.value)
    r.refKind match
      case RefKind.DBLP_MENTION =>
        val lw = works(r.sourceRecordId.value)
        val w = lw.value
        val m = w.authors(r.position.getOrElse(1) - 1)
        val c = dblpWork(base, w).copy(
          source = w.source.toString,
          displayNames = Vector(m.name),
          position = Some(m.position),
          teamSize = Some(w.authors.size),
          coauthors = w.authors.filter(_.position != m.position).map(_.name),
          orcids = ids(m.sourceAuthorIds, IdentifierScheme.ORCID),
          openalexIds = ids(m.sourceAuthorIds, IdentifierScheme.OPENALEX),
          dblpPids = ids(m.sourceAuthorIds, IdentifierScheme.DBLP_PID)
        )
        (c, sig ++ Vector(lw.origin) ++ meta.get(w.workId.value).map(_.origin).toVector)
      case RefKind.SOURCE_AUTHOR =>
        val lw = sourceWorks(r.sourceRecordId.value)
        val w = lw.value
        val a = w.authors(r.position.getOrElse(1) - 1)
        val c = sourceWork(base, w).copy(
          source = w.source.toString,
          displayNames = (Vector(a.name) ++ a.rawName).distinct,
          position = Some(a.position),
          teamSize = Some(w.authors.size),
          coauthors = w.authors.filter(_.position != a.position).map(_.name),
          orcids = ids(a.sourceAuthorIds, IdentifierScheme.ORCID),
          openalexIds = ids(a.sourceAuthorIds, IdentifierScheme.OPENALEX),
          affiliations = a.rawAffiliations
        )
        (c, sig :+ lw.origin)
      case _ =>
        val lp = persons(r.ref.value)
        val p = lp.value
        val main = (p.givenNames, p.familyName) match
          case (Some(g), Some(f)) => Vector(s"$g $f")
          case (g, f)             => (g.toVector ++ f.toVector)
        val c = base.copy(
          source = "ORCID",
          displayNames = (main ++ p.creditName.toVector).distinct,
          orcids = Vector(text(p.orcid)),
          affiliations = p.employments.flatMap(_.organizationName).distinct,
          claimedWorkDois = p.workDois.map(text)
        )
        (c, sig :+ lp.origin)

  private def work(w: WorkSignature, sig: Vector[Origin]) =
    val base = blank(w.ref, w.refKind, "", w.sourceRecordId.value)
    w.refKind match
      case RefKind.DBLP_WORK =>
        val lw = works(w.sourceRecordId.value)
        val c = dblpWork(base, lw.value).copy(
          source = lw.value.source.toString,
          authors = lw.value.authors.map(_.name)
        )
        (c, sig ++ Vector(lw.origin) ++ meta.get(lw.value.workId.value).map(_.origin).toVector)
      case _ =>
        val lw = sourceWorks(w.sourceRecordId.value)
        val c = sourceWork(base, lw.value).copy(
          source = lw.value.source.toString,
          authors = lw.value.authors.map(_.name),
          openalexIds = ids(lw.value.externalIds, IdentifierScheme.OPENALEX)
        )
        (c, sig :+ lw.origin)
