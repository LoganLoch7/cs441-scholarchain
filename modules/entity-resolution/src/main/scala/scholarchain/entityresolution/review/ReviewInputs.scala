package scholarchain.entityresolution.review

import java.nio.file.Path

import scholarchain.core.blocking.*
import scholarchain.core.enums.IdentifierScheme
import scholarchain.core.id.{CodePointOrder, OpenAlexId, OpenAlexKind, RunId, StableRef}
import scholarchain.core.model.*
import scholarchain.entityresolution.io.{DatasetReader, DblpRoute, InputFile, Loaded}
import scholarchain.entityresolution.io.{InputSharing, MetadataPool, RunDir, RunInputs}

/** The validated inputs of the review-queue builder: a source run (DBLP extract and source
  * normalization) and a blocking run (signatures, blocks, members, exact-identifier groups and
  * MatchCandidates) whose parent is the source run.
  */
// HA14: `dblpRoute` is the single DBLP extraction route of the source run (DblpRoute); `works` and
// `metadata` were read from its job. ReviewInputs.load always sets it from the classified source
// run. The default exists only so that hand-built values (tests) keep compiling; it is used for
// nothing but the dataset labels of findings.
final case class ReviewInputs(
    sourceRun: RunDir,
    blockingRun: RunDir,
    works: Vector[Loaded[WorkRecord]],
    metadata: Vector[Loaded[DblpWorkMetadata]],
    sourceWorks: Vector[Loaded[SourceWork]],
    persons: Vector[Loaded[SourcePerson]],
    signatures: Vector[Loaded[CandidateSignature]],
    blocks: Vector[Loaded[CandidateBlock]],
    members: Vector[Loaded[CandidateBlockMember]],
    groups: Vector[Loaded[ExactIdentifierGroup]],
    candidates: Vector[Loaded[MatchCandidate]],
    files: Vector[InputFile],
    coauthorContextMaxTeamSize: Int,
    dblpRoute: DblpRoute = DblpRoute.Sparql
)

object ReviewInputs:
  // the source-normalization job and its datasets (route-independent)
  val NormalizeJob = "source-normalize"
  val NormalizeDatasets: Vector[String] = Vector("source-work", "source-person")

  // the (job, dataset) pairs a source run of `route` must export: the DBLP datasets of the route's
  // job, then the source-normalization datasets
  def sourceJobs(route: DblpRoute): Vector[(String, String)] =
    DblpRoute.Datasets.map(route.job -> _) ++ NormalizeDatasets.map(NormalizeJob -> _)

  val BlockingLevels: Vector[String] =
    Vector("blocking-level-1", "blocking-level-2", "blocking-level-3")

  // HA14: None when the run shows no trace of a source run (no DBLP route, no source-normalization
  // dataset); otherwise its single complete DBLP route, or the findings why it has none
  // (DblpRoute.of: neither or both routes, incomplete route) and any missing normalization dataset
  private def sourceRoute(r: RunDir): Option[Either[Vector[String], DblpRoute]] =
    val normalize = NormalizeDatasets.filter(d => r.exports(NormalizeJob, d).nonEmpty)
    if DblpRoute.present(r).isEmpty && normalize.isEmpty then None
    else
      val at = s"source run ${r.runId.value}"
      val missing = NormalizeDatasets
        .filterNot(normalize.contains)
        .map(d => s"$at: $NormalizeJob/$d is not in the export index")
      val routed = DblpRoute.of(r) match
        case Right(rt) if missing.isEmpty => Right(rt)
        case Right(_)                     => Left(missing)
        case Left(es)                     => Left(es ++ missing)
      Some(routed)

  private def isBlockingRun(r: RunDir) =
    r.exports("candidate-signature", "candidate-signature").nonEmpty

  /** Reads the run directories (in any order): exactly one source run and one blocking run whose
    * parent runs include the source run. Every record is validated by its core codec.
    */
  // HA14: a source run carries exactly one complete DBLP extraction route (DblpRoute); a run with
  // neither, both or an incomplete route is rejected with its findings
  // HA18: every load creates its OWN bounded metadata pool (`sharing`, default
  // MetadataPool.Default); repeated low-cardinality metadata strings of the loaded records are
  // shared through it (InputSharing). The pool is unreachable once the load returns.
  // MetadataPool.Disabled (capacity 0) is the test seam: records are kept exactly as decoded.
  def load(
      roots: Vector[Path],
      sharing: MetadataPool.Limits = MetadataPool.Default
  ): Either[Vector[String], ReviewInputs] =
    loadWith(roots, MetadataPool(sharing))

  /** [[load]] with a caller-supplied pool (tests inspect what was pooled). */
  private[entityresolution] def loadWith(
      roots: Vector[Path],
      pool: MetadataPool
  ): Either[Vector[String], ReviewInputs] =
    val opened = roots.map(RunInputs.open)
    val openErrors = opened.collect { case Left(es) => es }.flatten
    if openErrors.nonEmpty then Left(openErrors)
    else
      val runs = opened.collect { case Right(r) => r }
      val classified = runs.map(r => r -> sourceRoute(r))
      val routeErrors = classified.collect { case (_, Some(Left(es))) => es }.flatten
      val sources = classified.collect { case (r, Some(Right(rt))) => (r, rt) }
      val blocking = runs.filter(isBlockingRun)
      if routeErrors.nonEmpty then Left(routeErrors)
      else
        (sources, blocking) match
          case (Vector((s, route)), Vector(b)) if s.runId != b.runId && runs.size == 2 =>
            if !b.manifest.parentRunIds.contains(s.runId) then
              Left(
                Vector(s"blocking run ${b.runId.value} does not name ${s.runId.value} as parent")
              )
            else read(s, route, b, InputSharing(pool))
          case _ =>
            Left(
              Vector("expected exactly two run directories: one source run and one blocking run")
            )

  private def read(
      s: RunDir,
      route: DblpRoute,
      b: RunDir,
      sh: InputSharing
  ): Either[Vector[String], ReviewInputs] =
    val reader = DatasetReader()
    val errors = Vector.newBuilder[String]
    def take[T](r: Either[Vector[String], Vector[Loaded[T]]]): Vector[Loaded[T]] =
      r match
        case Left(es) =>
          errors ++= es
          Vector.empty
        case Right(v) => v
    // every DBLP dataset from the ONE chosen route; never from the other route
    val works =
      take(reader.dataset[WorkRecord](s, route.job, DblpRoute.Work, _.provenance, sh.work))
    val meta = take(
      reader.dataset[DblpWorkMetadata](s, route.job, DblpRoute.Metadata, _.provenance, sh.metadata)
    )
    val sw = take(
      reader.dataset[SourceWork](s, NormalizeJob, "source-work", _.provenance, sh.sourceWork)
    )
    val sp = take(
      reader.dataset[SourcePerson](s, NormalizeJob, "source-person", _.provenance, sh.person)
    )
    val sigs = take(
      reader
        .dataset[CandidateSignature](
          b,
          "candidate-signature",
          "candidate-signature",
          _.provenance,
          sh.signature
        )
    )
    val blocks = BlockingLevels.flatMap(l =>
      take(reader.dataset[CandidateBlock](b, l, "candidate-block", _.provenance, sh.block))
    )
    val members = BlockingLevels.flatMap(l =>
      take(
        reader
          .dataset[CandidateBlockMember](b, l, "candidate-block-member", _.provenance, sh.member)
      )
    )
    val groups = take(
      reader.dataset[ExactIdentifierGroup](
        b,
        "exact-identifier",
        "exact-identifier-group",
        _.provenance,
        sh.group
      )
    )
    val mcs =
      take(
        reader.dataset[MatchCandidate](
          b,
          "candidate-join",
          "match-candidate",
          _.provenance,
          sh.candidate
        )
      )
    val maxTeam =
      b.manifest.parameters.get("blocking.coauthorContextMaxTeamSize").flatMap(_.toIntOption)
    if maxTeam.forall(_ < 1) then
      errors += "blocking run manifest: blocking.coauthorContextMaxTeamSize missing or invalid"
    if !b.manifest.parameters.get("blocking.version").contains(Blocking.Version) then
      errors += s"blocking run manifest: blocking.version is not ${Blocking.Version}"
    val errs = errors.result()
    if errs.nonEmpty then Left(errs)
    else
      val in = ReviewInputs(
        s,
        b,
        works,
        meta,
        sw,
        sp,
        sigs,
        blocks,
        members,
        groups,
        mcs,
        reader.files,
        maxTeam.getOrElse(0),
        route
      )
      // p0r7 (ER-8, m1): duplicate keys are rejected before any consumer builds a keyed map
      InputChecks.uniqueKeys(in) match
        case Vector() => Right(in)
        case dups     => Left(dups)

/** Verified block membership: every block of the run passed `CandidateBlockMembers.Verifier` over
  * its member lines in stream order, and `finish()` returned no finding.
  */
final case class VerifiedMembership(
    members: Map[BlockId, Vector[StableRef]],
    blocks: Map[BlockId, CandidateBlock]
):
  def memberCount: Int = members.valuesIterator.map(_.size).sum

object VerifiedMembership:
  /** Fails closed: any duplicate block, member line of an unknown block, or Verifier finding
    * (missing, extra, duplicate or misordered member, ordinal gap, wrong blockId / version / run,
    * inconsistent provenance, count or digest mismatch) rejects the WHOLE input. Members are fed in
    * stream order (file order of the dataset); they are never re-sorted before verification.
    */
  def verify(
      blocks: Vector[Loaded[CandidateBlock]],
      members: Vector[Loaded[CandidateBlockMember]]
  ): Either[Vector[String], VerifiedMembership] =
    val errors = Vector.newBuilder[String]
    val byId = blocks.groupBy(_.value.blockId)
    byId.toVector.filter(_._2.size > 1).map(_._1.value).sorted.foreach { id =>
      errors += s"block $id: duplicate CandidateBlock records"
    }
    val lines =
      scala.collection.mutable.LinkedHashMap.empty[BlockId, Vector[Loaded[CandidateBlockMember]]]
    members.foreach { m =>
      if !byId.contains(m.value.blockId) then
        errors += s"member ${m.origin.path}:${m.origin.line}: no CandidateBlock ${m.value.blockId.value}"
      else lines.update(m.value.blockId, lines.getOrElse(m.value.blockId, Vector.empty) :+ m)
    }
    val verified = Map.newBuilder[BlockId, Vector[StableRef]]
    blocks.sortBy(_.value.blockId.value)(using CodePointOrder.ordering).foreach { lb =>
      val block = lb.value
      val v = CandidateBlockMembers.Verifier(block)
      val ms = lines.getOrElse(block.blockId, Vector.empty)
      val findings = ms.flatMap(m => v.accept(m.value)) ++ v.finish()
      if findings.nonEmpty || !v.verified then
        errors += s"block ${block.renderedKey} (${block.blockId.value}): membership rejected: " +
          findings.map(_.toString).mkString("; ")
      else verified += block.blockId -> ms.map(_.value.ref)
    }
    val errs = errors.result()
    if errs.nonEmpty then Left(errs)
    else Right(VerifiedMembership(verified.result(), byId.view.mapValues(_.head.value).toMap))

/** Cross-dataset consistency checks of the inputs (all fail closed). */
object InputChecks:
  /** Findings for every key that occurs more than once in `records` (p0r7, ER-8 m1): byte-identical
    * duplicates AND conflicting duplicates alike, each named with its key and count. Counting is
    * done without building a keyed map of the records, so nothing is collapsed before the check.
    */
  def duplicateKeys[T](dataset: String, keyName: String, records: Vector[T])(
      key: T => String
  ): Vector[String] =
    val counts = scala.collection.mutable.HashMap.empty[String, Int]
    records.foreach(r => counts.updateWith(key(r))(n => Some(n.getOrElse(0) + 1)))
    counts.toVector
      .filter(_._2 > 1)
      .sortBy(_._1)(using CodePointOrder.ordering)
      .map((k, n) =>
        s"$dataset: duplicate key $keyName '$k' ($n records; duplicate input records are " +
          "rejected whether identical or conflicting)"
      )

  /** A map of input records by a key that [[uniqueKeys]] has already checked (p0r7, ER-8 m1). It
    * never collapses a record: a duplicate key here (possible only when a caller skipped the
    * checks, for example a hand-built [[ReviewInputs]]) throws instead of keeping one row.
    */
  def uniqueMap[T, V](dataset: String, keyName: String, records: Vector[T])(key: T => String)(
      value: T => V
  ): Map[String, V] =
    duplicateKeys(dataset, keyName, records)(key) match
      case Vector() => records.map(r => key(r) -> value(r)).toMap
      case dups     => throw IllegalStateException(dups.mkString("; "))

  /** Every keyed input dataset has unique keys (p0r7, ER-8 m1). The datasets are keyed by these
    * fields downstream (signature rebuild, record evidence, contexts, clustering), where a
    * duplicate would otherwise silently keep one row: `work` and `dblp-work-metadata` by `workId`,
    * `source-work` by `sourceRecordId`, `source-person` by `sourceRecordId` and by its ref,
    * `candidate-signature` by `ref`, `match-candidate` by `pairId`, `exact-identifier-group` by
    * scheme and normalized value. (`candidate-block` duplicates are rejected by
    * [[VerifiedMembership.verify]], member lines by the core membership verifier.) Runs at load
    * time ([[ReviewInputs.load]]) and again first in every consumer that receives a
    * [[ReviewInputs]] value, so no decision, evidence, review queue or output is produced from
    * duplicated input.
    */
  def uniqueKeys(in: ReviewInputs): Vector[String] =
    duplicateKeys(in.dblpRoute.label(DblpRoute.Work), "workId", in.works)(_.value.workId.value) ++
      duplicateKeys(in.dblpRoute.label(DblpRoute.Metadata), "workId", in.metadata)(
        _.value.workId.value
      ) ++
      duplicateKeys("source-normalize/source-work", "sourceRecordId", in.sourceWorks)(
        _.value.sourceRecordId.value
      ) ++
      duplicateKeys("source-normalize/source-person", "sourceRecordId", in.persons)(
        _.value.sourceRecordId.value
      ) ++
      duplicateKeys(
        "source-normalize/source-person",
        "ref",
        in.persons.filter(_.value.ref.nonEmpty)
      )(
        _.value.ref.fold("")(_.value)
      ) ++
      duplicateKeys("candidate-signature/candidate-signature", "ref", in.signatures)(
        _.value.ref.value
      ) ++
      duplicateKeys("candidate-join/match-candidate", "pairId", in.candidates)(
        _.value.pairId.value
      ) ++
      duplicateKeys("exact-identifier/exact-identifier-group", "scheme+normalizedValue", in.groups)(
        g => s"${g.value.scheme}:${g.value.normalizedValue}"
      )

  /** The blocking-v1 identifier key kind of an exact-identifier group, when it has one. */
  def keyKindOf(g: ExactIdentifierGroup): Option[String] = g.scheme match
    case IdentifierScheme.ORCID    => Some("id-orcid")
    case IdentifierScheme.DOI      => Some("id-doi")
    case IdentifierScheme.ARXIV    => Some("id-arxiv")
    case IdentifierScheme.OPENALEX =>
      Option.when(OpenAlexId.kindOf(g.normalizedValue).contains(OpenAlexKind.WORK))(
        "id-openalex-work"
      )
    case _ => None

  /** Versions and run identity of the derived records. */
  def versions(in: ReviewInputs): Vector[String] =
    val b = Vector.newBuilder[String]
    val run: RunId = in.blockingRun.runId
    in.signatures.foreach { s =>
      if s.value.blockingVersion != Blocking.Version then
        b += s"signature ${s.value.ref.value}: blockingVersion ${s.value.blockingVersion}"
      if s.value.runId != run then b += s"signature ${s.value.ref.value}: another run"
    }
    in.blocks.foreach { k =>
      if k.value.blockingVersion != Blocking.Version || k.value.runId != run then
        b += s"block ${k.value.renderedKey}: wrong blockingVersion or run"
    }
    in.candidates.foreach { c =>
      val v = c.value
      if v.blockingVersion != Blocking.Version || v.featureVersion != CandidateFeatures.Version ||
        v.runId != run
      then b += s"candidate ${v.pairId.value}: wrong blocking/feature version or run"
    }
    in.groups.foreach { g =>
      if g.value.provenance.runId != run then b += s"group ${g.value.normalizedValue}: another run"
    }
    b.result()

  /** Signatures recomputed from the validated source records with the core builders must equal the
    * signature dataset exactly (same refs, same digests): the queue's source context and the
    * blocking evidence then describe the same records. Duplicate input keys (p0r7, ER-8 m1) are
    * findings here too, before the sidecar map is built.
    */
  def signaturesMatchSources(in: ReviewInputs): Vector[String] =
    uniqueKeys(in) match
      case Vector() => signaturesOfUniqueSources(in)
      case dups     => dups

  private def signaturesOfUniqueSources(in: ReviewInputs): Vector[String] =
    val b = Vector.newBuilder[String]
    // keys are unique (checked by the caller), so this map collapses nothing
    val meta = uniqueMap(in.dblpRoute.label(DblpRoute.Metadata), "workId", in.metadata)(
      _.value.workId.value
    )(_.value)
    val expected = Vector.newBuilder[(String, String)]
    in.works.foreach { lw =>
      val w = lw.value
      w.authors.foreach { m =>
        ResearcherSignature.forDblpMention(w, m.position) match
          case Some(s) => expected += s.ref.value -> CandidateSignature.digestOf(s)
          case None    => b += s"work ${w.workId.value}: no signature for position ${m.position}"
      }
      WorkSignature.forDblpWork(w, meta.get(w.workId.value)) match
        case Some(s) => expected += s.ref.value -> CandidateSignature.digestOf(s)
        case None    => b += s"work ${w.workId.value}: no work signature"
    }
    in.sourceWorks.foreach { lw =>
      val w = lw.value
      w.authors.foreach { a =>
        ResearcherSignature.forSourceAuthor(w, a.position) match
          case Some(s) => expected += s.ref.value -> CandidateSignature.digestOf(s)
          case None => b += s"source work ${w.sourceRecordId.value}: no signature for ${a.position}"
      }
      WorkSignature.forSourceWork(w) match
        case Some(s) => expected += s.ref.value -> CandidateSignature.digestOf(s)
        case None    => b += s"source work ${w.sourceRecordId.value}: no work signature"
    }
    in.persons.foreach { lp =>
      ResearcherSignature.forPerson(lp.value) match
        case Some(s) => expected += s.ref.value -> CandidateSignature.digestOf(s)
        case None    => b += s"person ${lp.value.sourceRecordId.value}: no signature"
    }
    val exp = expected.result()
    val expMap = exp.toMap
    if expMap.size != exp.size then b += "source records produce duplicate signature refs"
    val actual = in.signatures.map(s => s.value.ref.value -> s.value.signatureDigest)
    val actMap = actual.toMap
    if actMap.size != actual.size then b += "signature dataset has duplicate refs"
    val missing = expMap.keySet.diff(actMap.keySet).toVector.sorted
    val extra = actMap.keySet.diff(expMap.keySet).toVector.sorted
    missing.foreach(r => b += s"signature missing for source ref $r")
    extra.foreach(r => b += s"signature $r has no source record")
    expMap.keySet.intersect(actMap.keySet).toVector.sorted.foreach { r =>
      if expMap(r) != actMap(r) then
        b += s"signature $r differs from the core builder on its source"
    }
    b.result()

  /** MatchCandidates: both sides are signatures with the recorded digests, and the recorded
    * features equal core features-v1 recomputed from the signatures.
    */
  def candidates(in: ReviewInputs, sigs: Map[String, CandidateSignature]): Vector[String] =
    val b = Vector.newBuilder[String]
    val ids = in.candidates.map(_.value.pairId.value)
    if ids.distinct.size != ids.size then b += "duplicate MatchCandidate pairIds"
    in.candidates.foreach { lc =>
      val c = lc.value
      (sigs.get(c.refA.value), sigs.get(c.refB.value)) match
        case (Some(a), Some(z)) =>
          if a.signatureDigest != c.signatureDigestA || z.signatureDigest != c.signatureDigestB then
            b += s"candidate ${c.pairId.value}: signature digest mismatch"
          val f = Features.of(a, z, in.coauthorContextMaxTeamSize)
          if !f.contains(c.features) then
            b += s"candidate ${c.pairId.value}: features != features-v1"
        case _ => b += s"candidate ${c.pairId.value}: a side has no signature"
    }
    b.result()

  /** Exact-identifier groups with a blocking-v1 identifier key are consistent with the verified
    * IDENTIFIER_GROUP block of the same key, and vice versa. A truncated group's listed members
    * must be the code-point-smallest prefix of the verified membership; the group itself is NEVER
    * used as membership. A truncated group without a verified block fails closed (its hidden
    * members could cross splits).
    */
  def groups(in: ReviewInputs, vm: VerifiedMembership): Vector[String] =
    val b = Vector.newBuilder[String]
    val idBlocks = vm.blocks.values.filter(k =>
      k.status == BlockStatus.IDENTIFIER_GROUP && k.kind != "id-dblp-pid"
    )
    val seen = scala.collection.mutable.Set.empty[BlockId]
    in.groups.foreach { lg =>
      val g = lg.value
      keyKindOf(g) match
        case None =>
          if g.truncated then
            b += s"group ${g.scheme}:${g.normalizedValue} truncated without complete membership"
        case Some(kind) =>
          val id = BlockId.of(Blocking.Version, s"$kind:${g.normalizedValue}")
          (vm.blocks.get(id), vm.members.get(id)) match
            case (Some(k), Some(ms)) if k.status == BlockStatus.IDENTIFIER_GROUP =>
              seen += id
              val listed = g.members.map(_.value)
              val full = ms.map(_.value)
              if g.memberCount != ms.size.toLong then
                b += s"group $kind:${g.normalizedValue}: memberCount ${g.memberCount} != ${ms.size}"
              if full.take(listed.size) != listed || (!g.truncated && listed != full) then
                b += s"group $kind:${g.normalizedValue}: members differ from verified block"
            case _ => b += s"group $kind:${g.normalizedValue}: no verified IDENTIFIER_GROUP block"
    }
    idBlocks.filterNot(k => seen(k.blockId)).toVector.map(_.renderedKey).sorted.foreach { k =>
      b += s"block $k: IDENTIFIER_GROUP without an exact-identifier group"
    }
    b.result()

/** features-v1 of two signatures of the same kind (core CandidateFeatures). */
object Features:
  def of(a: CandidateSignature, b: CandidateSignature, maxTeam: Int): Option[Map[String, Double]] =
    (a.researcher, b.researcher, a.work, b.work) match
      case (Some(x), Some(y), _, _) => Some(CandidateFeatures.researcher(x, y, maxTeam))
      case (_, _, Some(x), Some(y)) => Some(CandidateFeatures.work(x, y))
      case _                        => None
