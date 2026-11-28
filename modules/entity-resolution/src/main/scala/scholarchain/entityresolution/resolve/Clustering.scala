package scholarchain.entityresolution.resolve

import scala.collection.mutable

import scholarchain.core.blocking.{CandidateEntityKind, CandidateSignature, RefKind}
import scholarchain.core.enums.{IdentifierScheme, IdentityLinkType, MatchOutcome, SourceType}
import scholarchain.core.id.{AuthorMentionId, CodePointOrder, Hashing, IdentityLinkId}
import scholarchain.core.id.{MatchDecisionId, ResearcherId, RunId, SourceRefs, StableRef}
import scholarchain.core.json.ScholarJson
import scholarchain.core.model.{CanonicalResearcher, ExternalIdentifier, IdentityLink}
import scholarchain.core.provenance.Provenance
import scholarchain.entityresolution.io.DblpRoute
import scholarchain.entityresolution.review.InputChecks

/** Cluster constraints (SPEC.md section 9). */
enum ClusterConstraint:
  /** Both clusters carry values of one authoritative scheme and the sets are disjoint. */
  case C1_DISJOINT_AUTHORITATIVE_ID

  /** The merge would put two DBLP mentions of one work, or two positions of one source work, in one
    * cluster.
    */
  case C2_SAME_RECORD_SLOT

  /** A member pair across the clusters has a REJECTED or CONFLICT decision (cannot-link). */
  case C3_CANNOT_LINK

  /** Researchers: a weak (PROBABILISTIC / LLM) edge may join two strong components only if every
    * pair of strong components of the merged cluster is directly linked by an ACCEPTED decision (no
    * closure through a chain of weak links).
    */
  case C4_WEAK_CHAIN

  /** Works: a source work ACCEPTED for two DBLP works attaches to neither. */
  case MULTI_ANCHOR

  /** Works: two DBLP works are never merged in v1. */
  case DBLP_DUPLICATE_CANDIDATE

  /** Works (introduced in p0r5, SPEC.md section 24.11; record-based since p0r6, section 25.2;
    * unchanged in p0r7): a cluster never holds both an ESTABLISHED preprint member and an
    * ESTABLISHED published member (the classes of [[WorkVersions.publicationClass]]: by identifier
    * or by DBLP record classification), not even through a third record such as an identifier-less
    * DBLP anchor: distinct publication objects are distinct works.
    */
  case C5_DISTINCT_PUBLICATION_OBJECT

object ClusterConstraint:
  given ScholarJson.ReadWriter[ClusterConstraint] =
    ScholarJson.enumReadWriter("ClusterConstraint", ClusterConstraint.values)

/** An ACCEPTED edge that a constraint kept from merging; the pair's effective status downstream is
  * UNRESOLVED (`CLUSTER_CONSTRAINT`). The MatchDecision itself is never rewritten.
  */
final case class ClusterViolation(
    schemaVersion: String,
    violationId: String,
    entityKind: CandidateEntityKind,
    pairId: String,
    decisionId: String,
    constraint: ClusterConstraint,
    conflictingRefs: Vector[String],
    detail: String,
    policyVersion: String,
    runId: String,
    provenance: Provenance
)

object ClusterViolation:
  val Schema = "er-cluster-violation-v2"
  given ScholarJson.ReadWriter[ClusterViolation] = ScholarJson.macroRW

/** One member of a researcher cluster with a ResearcherId (module dataset; gap G4). */
final case class ResearcherClusterMember(
    schemaVersion: String,
    researcherId: String,
    memberSupportRef: String,
    ref: String,
    refKind: RefKind,
    sourceRecordId: String,
    joinedBy: Option[String] = None,
    policyVersion: String,
    runId: String,
    provenance: Provenance
)

object ResearcherClusterMember:
  val Schema = "er-researcher-cluster-member-v2"
  given ScholarJson.ReadWriter[ResearcherClusterMember] = ScholarJson.macroRW

/** An issued ResearcherId (module registry; gap G5). The registry a run writes is CUMULATIVE: every
  * entry of the prior registry (basis `reused`, `originalBasis` = how it was first issued, its
  * original `policyVersion` and `issuedRunId` unchanged) plus the entries this run issued (basis
  * `orcid` or `anchor`). Later runs reuse an issued ID for the cluster that contains its anchor; an
  * issued ID is never rewritten or dropped, even when its anchor is absent from a run.
  * `provenance`: the run that wrote this registry line.
  */
final case class IssuedResearcherId(
    schemaVersion: String,
    researcherId: String,
    anchorMentionId: String,
    basis: String,
    policyVersion: String,
    issuedRunId: String,
    originalBasis: Option[String] = None,
    /** Always set on the lines a run writes; a prior registry line without it is accepted (the
      * identity's own provenance is `policyVersion` + `issuedRunId`).
      */
    provenance: Option[Provenance] = None
)

object IssuedResearcherId:
  val Schema = "er-issued-researcher-id-v2"
  val Bases: Set[String] = Set("orcid", "anchor")
  given ScholarJson.ReadWriter[IssuedResearcherId] = ScholarJson.macroRW

  /** Validates a prior registry (SPEC.md section 10.3): schema, ResearcherId and anchor syntax,
    * basis, labels, run IDs, ID form against its basis, and uniqueness of anchors and IDs. Every
    * problem is a finding (never an exception); entries are never collapsed silently.
    */
  def validate(entries: Vector[IssuedResearcherId]): Vector[String] =
    val b = Vector.newBuilder[String]
    entries.zipWithIndex.foreach { (e, i) =>
      val at = s"issued registry entry ${i + 1}"
      if e.schemaVersion != Schema then
        b += s"$at: schemaVersion '${e.schemaVersion}' is not $Schema"
      val rid = ResearcherId.parse(e.researcherId)
      rid.left.foreach(err => b += s"$at: researcherId '${e.researcherId}': $err")
      AuthorMentionId
        .parse(e.anchorMentionId)
        .left
        .foreach(err => b += s"$at: anchorMentionId '${e.anchorMentionId}': $err")
      val first = if e.basis == "reused" then e.originalBasis else Some(e.basis)
      if e.basis != "reused" && !Bases(e.basis) then b += s"$at: basis '${e.basis}' is unknown"
      if e.basis == "reused" && !e.originalBasis.exists(Bases) then
        b += s"$at: a reused entry needs originalBasis orcid or anchor"
      if e.basis != "reused" && e.originalBasis.nonEmpty then
        b += s"$at: originalBasis is only for reused entries"
      rid.foreach { r =>
        if first.contains("orcid") && !r.value.startsWith("orcid:") then
          b += s"$at: basis orcid but researcherId '${r.value}' is not an orcid: ID"
        if first.contains("anchor") && !r.value.startsWith("sc-researcher:") then
          b += s"$at: basis anchor but researcherId '${r.value}' is not an sc-researcher ID"
      }
      if !Provenance.isLabel(e.policyVersion) then
        b += s"$at: policyVersion '${e.policyVersion}' is not a label"
      RunId.parse(e.issuedRunId).left.foreach(err => b += s"$at: issuedRunId: $err")
    }
    def dups(f: IssuedResearcherId => String, what: String) =
      entries
        .groupBy(f)
        .toVector
        .filter(_._2.size > 1)
        .sortBy(_._1)(using CodePointOrder.ordering)
        .map((k, xs) => s"issued registry: $what '$k' appears ${xs.size} times")
    b.result() ++ dups(_.anchorMentionId, "anchor") ++ dups(_.researcherId, "researcherId")

/** One member of a work cluster (DBLP-anchored; gap G6). */
final case class WorkClusterMember(ref: String, refKind: RefKind, joinedBy: Option[String] = None)

object WorkClusterMember:
  given ScholarJson.ReadWriter[WorkClusterMember] = ScholarJson.macroRW

/** A work cluster: the canonical work is the DBLP WorkId; source works attach by ACCEPTED
  * decisions.
  */
final case class WorkCluster(
    schemaVersion: String,
    workId: String,
    members: Vector[WorkClusterMember],
    identityStatus: MatchOutcome,
    identityConfidence: Double,
    policyVersion: String,
    runId: String,
    provenance: Provenance
)

object WorkCluster:
  val Schema = "er-work-cluster-v2"
  given ScholarJson.ReadWriter[WorkCluster] = ScholarJson.macroRW

/** The clustering of one kind. */
final case class ClusterResult(
    clusters: Vector[Vector[String]],
    applied: Vector[Decided],
    violations: Vector[ClusterViolation],
    canonical: Vector[CanonicalResearcher],
    members: Vector[ResearcherClusterMember],
    links: Vector[IdentityLink],
    issued: Vector[IssuedResearcherId],
    workClusters: Vector[WorkCluster],
    orcidSplits: Vector[String],
    /** Fail-closed findings (malformed prior registry, an ID that cannot be made unique). */
    findings: Vector[String] = Vector.empty,
    /** Prior registry anchors absent from this run's clusters (carried forward unchanged). */
    registryAbsent: Vector[String] = Vector.empty,
    /** Computed IDs refused because they were already issued or used (the cluster got its anchor ID
      * instead and is UNRESOLVED).
      */
    idCollisions: Vector[String] = Vector.empty
)

/** Deterministic greedy clustering with auditable cannot-link constraints (SPEC.md sections 9 and
  * 10). ACCEPTED decisions are the only merge edges, in the order path rank, confidence descending,
  * pairId. No closure through a conflict, a rejection, a disjoint authoritative ID or (researchers)
  * a chain of weak links.
  */
object Clustering:
  private val ord = CodePointOrder.ordering

  private final class UnionFind(nodes: Iterable[String]):
    private val parent = mutable.Map.from(nodes.map(n => n -> n))
    def find(x: String): String =
      val p = parent(x)
      if p == x then x
      else
        val r = find(p)
        parent.update(x, r)
        r
    def union(a: String, b: String): String =
      val ra = find(a)
      val rb = find(b)
      if ra == rb then ra
      else if CodePointOrder.compare(ra, rb) < 0 then
        parent.update(rb, ra)
        ra
      else
        parent.update(ra, rb)
        rb

  /** Cluster state per root. */
  private final case class State(
      members: Vector[String],
      ids: Map[ErScheme, Set[String]],
      slots: Map[String, Set[Int]],
      /** Works: the identifier classes of the members (`preprint`, `published`). */
      classes: Set[String] = Set.empty
  ):
    def merge(o: State): State =
      State(
        members ++ o.members,
        (ids.keySet ++ o.ids.keySet)
          .map(k => k -> (ids.getOrElse(k, Set.empty) ++ o.ids.getOrElse(k, Set.empty)))
          .toMap,
        (slots.keySet ++ o.slots.keySet)
          .map(k => k -> (slots.getOrElse(k, Set.empty) ++ o.slots.getOrElse(k, Set.empty)))
          .toMap,
        classes ++ o.classes
      )

  def edgeOrder(d: Decided): (Int, Double, String) =
    (d.path.rank, -d.decision.confidence, d.pair.pairId.value)

  private def violation(
      kind: CandidateEntityKind,
      d: Decided,
      c: ClusterConstraint,
      refs: Vector[String],
      detail: String
  ): ClusterViolation =
    val sorted = refs.distinct.sorted(using ord)
    ClusterViolation(
      ClusterViolation.Schema,
      "er-violation:v1:" + Hashing.digest(
        "er-cluster-violation",
        d.pair.pairId.value,
        c.toString,
        sorted.mkString(" ")
      ),
      kind,
      d.pair.pairId.value,
      d.decision.decisionId.value,
      c,
      sorted,
      detail,
      d.decision.policyVersion,
      d.decision.runId.value,
      Provenance(
        sourceType = SourceType.SCHOLARCHAIN,
        inputRunIds = d.decision.provenance.inputRunIds,
        supportRef = Some(d.decision.decisionId.value),
        step = ErVersions.ClusterStep,
        stepVersion = ErVersions.StepVersion,
        policyVersion = Some(d.decision.policyVersion),
        runId = d.decision.runId
      )
    )

  private def slotOf(s: CandidateSignature): Option[(String, Int)] =
    s.researcher.flatMap(r => r.workRef.flatMap(w => r.position.map(p => w.value -> p)))

  private def authoritative(kind: CandidateEntityKind): Vector[ErScheme] =
    ErScheme.values.toVector.filter(s => s.kind == kind && s.conflicts)

  /** Clusters one kind. `sigs`: every signature of the kind (all are nodes). `records` (p0r6): the
    * record-level publication-type evidence of DBLP works ([[VerifiedInputs.records]]), used by the
    * work-cluster constraint C5 together with identifiers.
    */
  def cluster(
      kind: CandidateEntityKind,
      sigs: Vector[CandidateSignature],
      decided: Vector[Decided],
      extras: Vector[ExtraIdentifier],
      records: Map[String, RecordEvidence] = Map.empty
  ): (Vector[Vector[String]], Vector[Decided], Vector[ClusterViolation]) =
    def recordOf(r: String) = records.getOrElse(r, RecordEvidence.Empty)
    val nodes = sigs.map(_.ref.value).sorted(using ord)
    val uf = UnionFind(nodes)
    val state = mutable.Map.empty[String, State]
    val schemes = authoritative(kind)
    sigs.foreach { s =>
      val side = SideIds.of(s, extras)
      state.update(
        s.ref.value,
        State(
          Vector(s.ref.value),
          schemes.map(x => x -> side.get(x).toSet).filter(_._2.nonEmpty).toMap,
          slotOf(s).map((w, p) => w -> Set(p)).toMap,
          if kind == CandidateEntityKind.WORK then
            WorkVersions.publicationClass(s, side, recordOf(s.ref.value)).toSet
          else Set.empty
        )
      )
    }
    val cannot = mutable.Map.empty[String, Set[String]]
    decided
      .filter(d =>
        d.decision.decision == MatchOutcome.REJECTED || d.decision.decision == MatchOutcome.CONFLICT
      )
      .foreach { d =>
        val a = d.pair.a.ref.value
        val b = d.pair.b.ref.value
        cannot.update(a, cannot.getOrElse(a, Set.empty) + b)
        cannot.update(b, cannot.getOrElse(b, Set.empty) + a)
      }
    val accepted = decided.filter(_.decision.decision == MatchOutcome.ACCEPTED).sortBy(edgeOrder)
    val applied = Vector.newBuilder[Decided]
    val violations = Vector.newBuilder[ClusterViolation]
    val isDblpWork =
      sigs.filter(_.work.exists(_.refKind == RefKind.DBLP_WORK)).map(_.ref.value).toSet

    // works: DBLP x DBLP never merges; a source work accepted for two DBLP works attaches to neither
    val blocked = mutable.Map.empty[String, ClusterViolation]
    if kind == CandidateEntityKind.WORK then
      accepted.foreach { d =>
        val a = d.pair.a.ref.value
        val b = d.pair.b.ref.value
        if isDblpWork(a) && isDblpWork(b) then
          blocked.update(
            d.pair.pairId.value,
            violation(
              kind,
              d,
              ClusterConstraint.DBLP_DUPLICATE_CANDIDATE,
              Vector(a, b),
              "two DBLP works are never merged in v1"
            )
          )
      }
      accepted
        .filterNot(d => blocked.contains(d.pair.pairId.value))
        .flatMap { d =>
          val a = d.pair.a.ref.value
          val b = d.pair.b.ref.value
          if isDblpWork(a) then Some(b -> d) else if isDblpWork(b) then Some(a -> d) else None
        }
        .groupMap(_._1)(_._2)
        .foreach { (source, ds) =>
          if ds.size > 1 then
            val anchors = ds.map(d =>
              if d.pair.a.ref.value == source then d.pair.b.ref.value else d.pair.a.ref.value
            )
            ds.foreach(d =>
              blocked.update(
                d.pair.pairId.value,
                violation(
                  kind,
                  d,
                  ClusterConstraint.MULTI_ANCHOR,
                  source +: anchors,
                  s"$source is ACCEPTED for ${anchors.size} DBLP works"
                )
              )
            )
        }

    val sides = sigs.map(s => s.ref.value -> SideIds.of(s, extras)).toMap
    def sideOf(r: String): SideIds = sides(r)

    // strong components (EXACT_ID, DETERMINISTIC) after the strong pass
    val strongOf = mutable.Map.empty[String, String]
    def check(d: Decided, ra: String, rb: String): Option[ClusterViolation] =
      val x = state(ra)
      val y = state(rb)
      val c1 = schemes.find(s =>
        x.ids.contains(s) && y.ids.contains(s) && x.ids(s).intersect(y.ids(s)).isEmpty
      )
      val c2 = x.slots.keySet.intersect(y.slots.keySet).toVector.sorted(using ord).headOption
      lazy val c3 = x.members.iterator
        .flatMap(m => cannot.getOrElse(m, Set.empty).filter(y.members.contains).map(m -> _))
        .nextOption()
      val c5 = kind == CandidateEntityKind.WORK &&
        ((x.classes("preprint") && y.classes("published")) ||
          (x.classes("published") && y.classes("preprint")))
      def classOf(m: String): Option[String] =
        sigs
          .find(_.ref.value == m)
          .flatMap(s => WorkVersions.publicationClass(s, sideOf(m), recordOf(m)))
      Option
        .when(c5) {
          violation(
            kind,
            d,
            ClusterConstraint.C5_DISTINCT_PUBLICATION_OBJECT,
            (x.members ++ y.members).filter(m => classOf(m).nonEmpty).sorted(using ord),
            "an established preprint and an established published work (identifier or DBLP " +
              "record evidence) are distinct publication objects"
          )
        }
        .orElse(
          c1.map { s =>
            violation(
              kind,
              d,
              ClusterConstraint.C1_DISJOINT_AUTHORITATIVE_ID,
              (x.members ++ y.members).filter(m => sideOf(m).get(s).nonEmpty),
              s"$s: {${x.ids(s).toVector.sorted(using ord).mkString(",")}} vs " +
                s"{${y.ids(s).toVector.sorted(using ord).mkString(",")}}"
            )
          }.orElse(c2.map { rec =>
            val refs = (x.members ++ y.members).filter(m =>
              m.startsWith(s"mention:$rec#") || m.startsWith(s"${SourceRefs.AuthorPrefix}$rec#")
            )
            violation(
              kind,
              d,
              ClusterConstraint.C2_SAME_RECORD_SLOT,
              refs,
              s"two positions of $rec"
            )
          }).orElse(c3.map { (m, o) =>
            violation(
              kind,
              d,
              ClusterConstraint.C3_CANNOT_LINK,
              Vector(m, o),
              "REJECTED or CONFLICT"
            )
          })
        )

    def apply(d: Decided, ra: String, rb: String): Unit =
      val merged = state(ra).merge(state(rb))
      state.remove(ra)
      state.remove(rb)
      state.update(uf.union(ra, rb), merged)
      applied += d

    val (strong, weak) = accepted.partition(_.path.strong)
    strong.foreach { d =>
      blocked.get(d.pair.pairId.value) match
        case Some(v) => violations += v
        case None    =>
          val ra = uf.find(d.pair.a.ref.value)
          val rb = uf.find(d.pair.b.ref.value)
          if ra != rb then
            check(d, ra, rb) match
              case Some(v) => violations += v
              case None    => apply(d, ra, rb)
    }
    nodes.foreach(n => strongOf.update(n, uf.find(n)))
    val linkedComps = mutable.Set.empty[(String, String)]
    accepted.foreach { d =>
      val x = strongOf(d.pair.a.ref.value)
      val y = strongOf(d.pair.b.ref.value)
      if x != y then linkedComps += (if CodePointOrder.compare(x, y) < 0 then (x, y) else (y, x))
    }
    def linked(x: String, y: String): Boolean =
      x == y || linkedComps.contains(if CodePointOrder.compare(x, y) < 0 then (x, y) else (y, x))
    weak.foreach { d =>
      blocked.get(d.pair.pairId.value) match
        case Some(v) => violations += v
        case None    =>
          val ra = uf.find(d.pair.a.ref.value)
          val rb = uf.find(d.pair.b.ref.value)
          if ra != rb then
            check(d, ra, rb) match
              case Some(v) => violations += v
              case None    =>
                val cx = state(ra).members.map(strongOf).distinct
                val cy = state(rb).members.map(strongOf).distinct
                val chain =
                  if kind != CandidateEntityKind.RESEARCHER then None
                  else
                    cx.iterator
                      .flatMap(x => cy.iterator.filterNot(y => linked(x, y)).map(x -> _))
                      .nextOption()
                chain match
                  case Some((x, y)) =>
                    violations += violation(
                      kind,
                      d,
                      ClusterConstraint.C4_WEAK_CHAIN,
                      Vector(x, y, d.pair.a.ref.value, d.pair.b.ref.value),
                      s"components of $x and $y have no direct ACCEPTED decision"
                    )
                  case None => apply(d, ra, rb)
    }
    val clusters = nodes
      .groupBy(uf.find)
      .values
      .map(_.sorted(using ord))
      .toVector
      .sortBy(_.head)(using ord)
    (clusters, applied.result(), violations.result())

  // ------------------------------------------------------------------ researcher mapping

  private def externalIds(
      v: VerifiedInputs,
      members: Vector[String]
  ): Vector[ExternalIdentifier] =
    // p0r7 (ER-8, m1): unique keys (VerifiedInputs.verify); never a silent collapse
    val works =
      InputChecks.uniqueMap(v.in.dblpRoute.label(DblpRoute.Work), "workId", v.in.works)(
        _.value.workId.value
      )(_.value)
    val sourceWorks =
      InputChecks.uniqueMap("source-normalize/source-work", "sourceRecordId", v.in.sourceWorks)(
        _.value.sourceRecordId.value
      )(_.value)
    val persons = InputChecks.uniqueMap(
      "source-normalize/source-person",
      "ref",
      v.in.persons.filter(_.value.ref.nonEmpty)
    )(_.value.ref.fold("")(_.value))(_.value)
    val keep = Set(IdentifierScheme.ORCID, IdentifierScheme.DBLP_PID)
    val all = members.flatMap { m =>
      v.sigs.get(m).flatMap(_.researcher).toVector.flatMap { r =>
        r.refKind match
          case RefKind.DBLP_MENTION =>
            works
              .get(r.sourceRecordId.value)
              .toVector
              .flatMap(w =>
                r.position.flatMap(p => w.authors.lift(p - 1)).toVector.flatMap(_.sourceAuthorIds)
              )
          case RefKind.SOURCE_AUTHOR =>
            sourceWorks
              .get(r.sourceRecordId.value)
              .toVector
              .flatMap(w =>
                r.position.flatMap(p => w.authors.lift(p - 1)).toVector.flatMap(_.sourceAuthorIds)
              )
          case _ =>
            persons
              .get(m)
              .toVector
              .map(p =>
                ExternalIdentifier(IdentifierScheme.ORCID, p.orcid.raw, p.orcid.value, p.provenance)
              )
      }
    }
    all
      .filter(e => keep(e.scheme) && e.normalized.nonEmpty)
      .groupBy(e => (e.scheme, e.normalized))
      .values
      .map(_.head)
      .toVector
      .sortBy(e => (e.scheme.ordinal, e.normalized.getOrElse("")))

  /** Maps researcher clusters to CanonicalResearcher, members, identity links and issued IDs
    * (SPEC.md section 10). `prior`: issued IDs of earlier runs (never rewritten).
    */
  def researchers(
      v: VerifiedInputs,
      ctx: RunContext,
      decided: Vector[Decided],
      prior: Vector[IssuedResearcherId]
  ): ClusterResult =
    val kind = CandidateEntityKind.RESEARCHER
    val sigs = v.in.signatures.map(_.value).filter(_.researcher.nonEmpty)
    val (clusters, applied, violations) = cluster(kind, sigs, decided, ctx.extras)
    val sigOf = v.sigs
    val refKind = (r: String) => sigOf(r).researcher.get.refKind
    val violated = violations.flatMap(x => Vector(x.pairId)).toSet
    val byRef = mutable.Map.empty[String, Vector[Decided]]
    decided.foreach { d =>
      Vector(d.pair.a.ref.value, d.pair.b.ref.value).foreach(r =>
        byRef.update(r, byRef.getOrElse(r, Vector.empty) :+ d)
      )
    }
    val appliedIds = applied.map(_.pair.pairId.value).toSet
    val appliedOrder = applied.sortBy(edgeOrder)
    val withMentions = clusters.filter(_.exists(r => refKind(r) == RefKind.DBLP_MENTION))

    // ORCID-based IDs: exactly one ORCID, asserted by a DBLP mention or an ORCID person record,
    // and claimed by only one cluster (otherwise none of the clusters gets it).
    def orcidCandidate(c: Vector[String]): Option[String] =
      val orcids = c.flatMap(r => sigOf(r).researcher.get.orcids).distinct
      val reliable = c
        .filter(r => refKind(r) == RefKind.DBLP_MENTION || refKind(r) == RefKind.SOURCE_PERSON)
        .flatMap(r => sigOf(r).researcher.get.orcids)
        .distinct
      orcids match
        case Vector(o) if reliable.contains(o) => Some(o)
        case _                                 => None
    val claims = withMentions.flatMap(orcidCandidate).groupBy(identity).view.mapValues(_.size)
    val splits = claims.filter(_._2 > 1).keys.toVector.sorted(using ord)

    val registryFindings = IssuedResearcherId.validate(prior)
    if registryFindings.nonEmpty then
      return ClusterResult(
        clusters,
        applied,
        violations,
        Vector.empty,
        Vector.empty,
        Vector.empty,
        Vector.empty,
        Vector.empty,
        splits,
        findings = registryFindings
      )
    // validated: anchors and IDs are unique, so these maps never collapse an entry
    val priorByAnchor = prior.map(p => p.anchorMentionId -> p).toMap
    val canonical = Vector.newBuilder[CanonicalResearcher]
    val members = Vector.newBuilder[ResearcherClusterMember]
    val links = Vector.newBuilder[IdentityLink]
    val issued = Vector.newBuilder[IssuedResearcherId]
    val findings = Vector.newBuilder[String]
    val collisions = Vector.newBuilder[String]
    val prov = (supportRef: Option[String]) =>
      Provenance(
        sourceType = SourceType.SCHOLARCHAIN,
        inputRunIds = v.parents,
        supportRef = supportRef,
        step = ErVersions.ClusterStep,
        stepVersion = ErVersions.StepVersion,
        policyVersion = Some(ctx.policy.policyVersion),
        runId = ctx.runId
      )

    def pathBetween(c: Vector[String], from: String, to: String): Option[Decided] =
      val adj = applied
        .filter(d => c.contains(d.pair.a.ref.value))
        .flatMap(d => Vector(d.pair.a.ref.value -> d, d.pair.b.ref.value -> d))
        .groupMap(_._1)(_._2)
      val seen = mutable.Set(from)
      val queue = mutable.Queue(from -> Option.empty[Decided])
      var found: Option[Decided] = None
      while queue.nonEmpty && found.isEmpty do
        val (n, first) = queue.dequeue()
        if n == to then found = first
        else
          adj.getOrElse(n, Vector.empty).sortBy(edgeOrder).foreach { d =>
            val o = if d.pair.a.ref.value == n then d.pair.b.ref.value else d.pair.a.ref.value
            if seen.add(o) then queue.enqueue(o -> first.orElse(Some(d)))
          }
      found

    // pass 1: anchors and reused prior IDs
    final case class Slot(
        c: Vector[String],
        mentions: Vector[AuthorMentionId],
        anchor: AuthorMentionId,
        priorHere: Vector[IssuedResearcherId]
    )
    val slots = withMentions.flatMap { c =>
      val mentions = c
        .filter(r => refKind(r) == RefKind.DBLP_MENTION)
        .flatMap(r => AuthorMentionId.parse(r).toOption)
        .sortBy(_.value)(using ord)
      ResearcherId.anchorOf(mentions).map { anchor =>
        Slot(
          c,
          mentions,
          anchor,
          mentions.flatMap(m => priorByAnchor.get(m.value)).sortBy(_.researcherId)(using ord)
        )
      }
    }
    // pass 2: IDs. Every prior ID is taken whether or not its anchor is present; a computed ID that
    // is already taken (by the registry or by another cluster of this run) is refused.
    val taken = mutable.Map.from(prior.map(p => p.researcherId -> p.anchorMentionId))
    val ids = mutable.Map.empty[Int, (ResearcherId, String)]
    val collided = mutable.Set.empty[Int]
    slots.zipWithIndex.foreach { (sl, i) =>
      sl.priorHere.headOption.flatMap(p => ResearcherId.parse(p.researcherId).toOption).foreach {
        r => ids.update(i, (r, "reused"))
      }
    }
    slots.zipWithIndex.sortBy(_._1.anchor.value)(using ord).foreach { (sl, i) =>
      if !ids.contains(i) then
        val anchorId = ResearcherId.scholarChain(ctx.policy.policyVersion, sl.anchor)
        val orcidId = orcidCandidate(sl.c)
          .filterNot(splits.contains)
          .flatMap(o => ResearcherId.fromValidatedOrcid(o).toOption)
        val chosen = orcidId match
          case Some(r) if taken.contains(r.value) =>
            collisions += s"${r.value} (cluster anchor ${sl.anchor.value}) is already issued to " +
              s"anchor ${taken(r.value)}; issued ${anchorId.value} instead"
            collided += i
            slots.indices
              .find(j => ids.get(j).exists(_._1.value == r.value))
              .foreach(collided += _)
            (anchorId, "anchor")
          case Some(r) => (r, "orcid")
          case None    => (anchorId, "anchor")
        if taken.contains(chosen._1.value) then
          findings += s"cannot issue a unique ResearcherId for anchor ${sl.anchor.value}: " +
            s"${chosen._1.value} is already issued to anchor ${taken(chosen._1.value)}"
        else
          taken.update(chosen._1.value, sl.anchor.value)
          ids.update(i, chosen)
    }

    // pass 3: records
    slots.zipWithIndex.foreach { (sl, i) =>
      ids.get(i).foreach { (rid, basis) =>
        val c = sl.c
        val mentions = sl.mentions
        val anchor = sl.anchor
        val priorHere = sl.priorHere
        val supportRef = s"er-cluster-members:${rid.value}@${ctx.runId.value}"
        val clusterDecisions = c.flatMap(r => byRef.getOrElse(r, Vector.empty)).distinct
        val conflict = clusterDecisions.exists(_.decision.decision == MatchOutcome.CONFLICT)
        val open = clusterDecisions.exists(d =>
          d.decision.decision == MatchOutcome.UNRESOLVED || violated(d.pair.pairId.value)
        ) || orcidCandidate(c).exists(splits.contains) || collided(i)
        val status =
          if conflict then MatchOutcome.CONFLICT
          else if open then MatchOutcome.UNRESOLVED
          else MatchOutcome.ACCEPTED
        val edges = applied.filter(d => c.contains(d.pair.a.ref.value))
        val confidence = edges.map(_.decision.confidence).minOption.getOrElse(1.0)
        val anchorName = v.in.works
          .find(_.value.workId.value == anchor.workId.value)
          .flatMap(_.value.authors.lift(anchor.position - 1))
          .map(_.name)
          .getOrElse(anchor.value)
        canonical += CanonicalResearcher(
          researcherId = rid,
          displayName = anchorName,
          externalIds = externalIds(v, c),
          memberMentionIds = mentions,
          memberSupportRef = Some(supportRef),
          identityConfidence = confidence,
          identityStatus = status,
          policyVersion = ctx.policy.policyVersion,
          provenance = prov(Some(supportRef))
        )
        c.foreach { r =>
          val joined = appliedOrder.find(d =>
            (d.pair.a.ref.value == r || d.pair.b.ref.value == r) && appliedIds(d.pair.pairId.value)
          )
          members += ResearcherClusterMember(
            ResearcherClusterMember.Schema,
            rid.value,
            supportRef,
            r,
            refKind(r),
            sigOf(r).researcher.get.sourceRecordId.value,
            joined.map(_.decision.decisionId.value),
            ctx.policy.policyVersion,
            ctx.runId.value,
            prov(Some(supportRef))
          )
          if refKind(r) == RefKind.SOURCE_PERSON then
            joined.foreach { d =>
              StableRef.parse(r).toOption.foreach { to =>
                links += link(
                  rid,
                  to,
                  IdentityLinkType.HAS_EXTERNAL_ID,
                  d.decision.decisionId,
                  ctx,
                  v
                )
              }
            }
        }
        priorHere.drop(1).foreach { p =>
          for
            other <- ResearcherId.parse(p.researcherId).toOption
            to <- StableRef.parse(rid.value).toOption
            d <- pathBetween(c, p.anchorMentionId, priorHere.head.anchorMentionId)
          do links += link(other, to, IdentityLinkType.SAME_AS, d.decision.decisionId, ctx, v)
        }
        if priorHere.isEmpty then
          issued += IssuedResearcherId(
            IssuedResearcherId.Schema,
            rid.value,
            anchor.value,
            basis,
            ctx.policy.policyVersion,
            ctx.runId.value,
            None,
            Some(prov(Some(s"er-issued:${rid.value}")))
          )
      }
    }
    // the cumulative registry: every prior entry carried forward unchanged (basis reused), present
    // anchor or not, plus this run's new entries
    val presentAnchors = slots.flatMap(_.mentions.map(_.value)).toSet
    val carried = prior.map(p =>
      p.copy(
        schemaVersion = IssuedResearcherId.Schema,
        basis = "reused",
        originalBasis = p.originalBasis.orElse(Some(p.basis)),
        provenance = Some(prov(Some(s"er-issued:${p.researcherId}")))
      )
    )
    val absent = prior.map(_.anchorMentionId).filterNot(presentAnchors).sorted(using ord)
    val registry = (carried ++ issued.result()).sortBy(_.researcherId)(using ord)
    val canon = canonical.result().sortBy(_.researcherId.value)(using ord)
    ClusterResult(
      clusters,
      applied,
      violations,
      canon,
      members.result().sortBy(m => (m.researcherId, m.ref))(using Ordering.Tuple2(ord, ord)),
      links.result().sortBy(_.linkId.value)(using ord),
      registry,
      Vector.empty,
      splits,
      findings.result() ++ uniquenessFindings(canon, registry),
      absent,
      collisions.result()
    )

  /** IDs must be unique before anything is written: one canonical researcher per ResearcherId, one
    * registry entry per ID and per anchor, and every canonical ID in the registry.
    */
  def uniquenessFindings(
      canonical: Vector[CanonicalResearcher],
      registry: Vector[IssuedResearcherId]
  ): Vector[String] =
    def dups(xs: Vector[String], what: String) =
      xs.groupBy(identity)
        .toVector
        .filter(_._2.size > 1)
        .map(_._1)
        .sorted(using ord)
        .map(x => s"$what '$x' is not unique")
    val inRegistry = registry.map(_.researcherId).toSet
    dups(canonical.map(_.researcherId.value), "canonical researcherId") ++
      dups(registry.map(_.researcherId), "registry researcherId") ++
      dups(registry.map(_.anchorMentionId), "registry anchor") ++
      canonical
        .map(_.researcherId.value)
        .filterNot(inRegistry)
        .sorted(using ord)
        .map(x => s"canonical researcherId '$x' is not in the issued registry")

  private def link(
      from: ResearcherId,
      to: StableRef,
      t: IdentityLinkType,
      d: MatchDecisionId,
      ctx: RunContext,
      v: VerifiedInputs
  ): IdentityLink =
    IdentityLink(
      linkId = IdentityLinkId.of(from, to, t, ctx.policy.policyVersion),
      fromId = from,
      toId = to,
      linkType = t,
      policyVersion = ctx.policy.policyVersion,
      matchDecisionId = d,
      runId = ctx.runId,
      provenance = Provenance(
        sourceType = SourceType.SCHOLARCHAIN,
        inputRunIds = v.parents,
        supportRef = Some(d.value),
        step = ErVersions.ClusterStep,
        stepVersion = ErVersions.StepVersion,
        policyVersion = Some(ctx.policy.policyVersion),
        runId = ctx.runId
      )
    )

  // ------------------------------------------------------------------ work mapping

  def works(v: VerifiedInputs, ctx: RunContext, decided: Vector[Decided]): ClusterResult =
    val kind = CandidateEntityKind.WORK
    val sigs = v.in.signatures.map(_.value).filter(_.work.nonEmpty)
    val (clusters, applied, violations) = cluster(kind, sigs, decided, ctx.extras, v.records)
    val refKind = (r: String) => v.sigs(r).work.get.refKind
    val violated = violations.map(_.pairId).toSet
    val appliedOrder = applied.sortBy(edgeOrder)
    val wcs = clusters.flatMap { c =>
      c.find(r => refKind(r) == RefKind.DBLP_WORK).map { anchor =>
        val ds =
          decided.filter(d => c.contains(d.pair.a.ref.value) || c.contains(d.pair.b.ref.value))
        val status =
          if ds.exists(_.decision.decision == MatchOutcome.CONFLICT) then MatchOutcome.CONFLICT
          else if ds.exists(d =>
              d.decision.decision == MatchOutcome.UNRESOLVED || violated(d.pair.pairId.value)
            )
          then MatchOutcome.UNRESOLVED
          else MatchOutcome.ACCEPTED
        val edges = applied.filter(d => c.contains(d.pair.a.ref.value))
        WorkCluster(
          WorkCluster.Schema,
          anchor,
          c.map { r =>
            WorkClusterMember(
              r,
              refKind(r),
              appliedOrder
                .find(d => d.pair.a.ref.value == r || d.pair.b.ref.value == r)
                .filter(_ => r != anchor)
                .map(_.decision.decisionId.value)
            )
          },
          status,
          edges.map(_.decision.confidence).minOption.getOrElse(1.0),
          ctx.policy.policyVersion,
          ctx.runId.value,
          Provenance(
            sourceType = SourceType.SCHOLARCHAIN,
            inputRunIds = v.parents,
            supportRef = Some(s"er-work-cluster:$anchor@${ctx.runId.value}"),
            step = ErVersions.ClusterStep,
            stepVersion = ErVersions.StepVersion,
            policyVersion = Some(ctx.policy.policyVersion),
            runId = ctx.runId
          )
        )
      }
    }
    ClusterResult(
      clusters,
      applied,
      violations,
      Vector.empty,
      Vector.empty,
      Vector.empty,
      Vector.empty,
      wcs.sortBy(_.workId)(using ord),
      Vector.empty
    )
