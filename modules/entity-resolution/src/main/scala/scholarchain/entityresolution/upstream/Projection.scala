package scholarchain.entityresolution.upstream

import scala.collection.mutable

import scholarchain.core.blocking.RefKind
import scholarchain.core.enums.{IdentifierScheme, MatchOutcome, SourceRefKind, SourceType}
import scholarchain.core.enums.{UpstreamDataset, UpstreamRefOutcome}
import scholarchain.core.id.{CodePointOrder, MatchDecisionId, RefTarget, ResearcherId, RunId}
import scholarchain.core.id.{SourceRecordId, SourceRefMembershipId, SourceRefs, StableRef}
import scholarchain.core.id.{WorkId, WorkLinkId}
import scholarchain.core.model.{CounterpartLookup, MatchDecision, SourceRefMembership, WorkLink}
import scholarchain.core.provenance.Provenance
import scholarchain.entityresolution.resolve.{ClusterViolation, CountRow, ErScheme, MatchPath}

/** The rows of one projected dataset, one count per [[UpstreamRefOutcome]] (every category, zeros
  * included, in enum order) and module-private diagnostic counts (detail of the categories, the
  * decision-level view and row breakdowns; never a core contract).
  */
final case class Projected[T](
    rows: Vector[T],
    outcomes: Vector[(UpstreamRefOutcome, Long)],
    diagnostics: Vector[CountRow]
)

/** Projection of the pinned ER outputs into the core contracts work-link-v1 and
  * source-ref-membership-v1 (SPEC-P6-UPSTREAM-LINKS sections 1, 2 and 5; HA8). It reads ER OUTPUTS
  * only: no candidate is decided, nothing is re-clustered, no policy, threshold, feature or
  * blocking rule is involved.
  *
  * Rows come ONLY from actual cluster membership (`er-work-cluster-v2` SOURCE_WORK members;
  * `er-researcher-cluster-member-v2` SOURCE_AUTHOR / SOURCE_PERSON rows), each with the decision
  * that applied it (`joinedBy`). An ACCEPTED pair decision never creates or moves a row. Every
  * considered non-DBLP reference is classified once with [[UpstreamRefOutcome.classify]]; an
  * inconsistency (a reference in two clusters, an ACCEPTED decision neither applied nor blocked by
  * a recorded constraint, an output cluster that differs from the components of the applied
  * decisions, an anchored cluster missing from the output) fails the projection.
  */
object Projection:
  val Step = "entity-resolution.upstream-projection"
  val StepVersion = "er-upstream-projection-v1"

  /** The projection rules; their SHA-256 is the projection manifest's `configHash`. */
  val Rules: Vector[String] = Vector(
    s"$StepVersion: projection of er-work-cluster-v2 and er-researcher-cluster-member-v2 into " +
      "work-link-v1 and source-ref-membership-v1 (SPEC-P6-UPSTREAM-LINKS)",
    "work-link-v1 rows: every SOURCE_WORK member of every work cluster; matchDecisionId = joinedBy",
    "matchPath: the single path:<X> rule of the joinedBy decision",
    "identifierScheme: EXACT_ID decisions only; the single exact-id.<SCHEME>.match rule " +
      "mapped to the core scheme (DOI, ARXIV, OPENALEX_WORK/OPENALEX_AUTHOR -> OPENALEX, ORCID, " +
      "DBLP_PID)",
    "source-ref-membership-v1 rows: every SOURCE_AUTHOR / SOURCE_PERSON member row; DBLP_MENTION " +
      "rows are dropped (canonical memberMentionIds); never from pair decisions",
    "cluster / researcher identity status and confidence copied unchanged",
    "outcomes: UpstreamRefOutcome.classify per considered non-DBLP reference (members and " +
      "decision endpoints); constraint-blocked = an ACCEPTED decision naming the reference has a " +
      "cluster-violation record"
  )

  private val ord = CodePointOrder.ordering
  private val Accepted = MatchOutcome.ACCEPTED

  /** ER identifier scheme name (`exact-id.<NAME>.match`) -> core scheme. Schemes without a core
    * counterpart (Semantic Scholar, handle, repository URL) are absent: such a link fails closed.
    */
  val CoreSchemeOf: Map[String, IdentifierScheme] = Map(
    ErScheme.DOI.toString -> IdentifierScheme.DOI,
    ErScheme.ARXIV.toString -> IdentifierScheme.ARXIV,
    ErScheme.OPENALEX_WORK.toString -> IdentifierScheme.OPENALEX,
    ErScheme.ORCID.toString -> IdentifierScheme.ORCID,
    ErScheme.DBLP_PID.toString -> IdentifierScheme.DBLP_PID,
    ErScheme.OPENALEX_AUTHOR.toString -> IdentifierScheme.OPENALEX
  )

  def provenance(
      erRunId: RunId,
      support: MatchDecisionId,
      policyVersion: String,
      runId: RunId
  ): Provenance =
    Provenance(
      sourceType = SourceType.SCHOLARCHAIN,
      inputRunIds = Vector(erRunId),
      supportRef = Some(support.value),
      step = Step,
      stepVersion = StepVersion,
      policyVersion = Some(policyVersion),
      runId = runId
    )

  /** The path label of a decision: its single `path:<X>` rule, X a known path. */
  def pathOf(d: MatchDecision): Either[String, String] =
    d.rulesFired.filter(_.startsWith("path:")).map(_.drop(5)).distinct match
      case Vector(p) if MatchPath.values.exists(_.toString == p) => Right(p)
      case ps => Left(s"decision ${d.decisionId.value}: path rules ${ps.mkString(",")}")

  /** The identifier scheme of an EXACT_ID decision (its single `exact-id.<S>.match` rule); None for
    * every other path.
    */
  def schemeOf(d: MatchDecision, path: String): Either[String, Option[IdentifierScheme]] =
    if path != MatchPath.EXACT_ID.toString then Right(None)
    else
      val ms = d.rulesFired.collect {
        case r if r.startsWith("exact-id.") && r.endsWith(".match") =>
          r.stripPrefix("exact-id.").stripSuffix(".match")
      }.distinct
      ms match
        case Vector(s) =>
          CoreSchemeOf
            .get(s)
            .map(Some(_))
            .toRight(s"decision ${d.decisionId.value}: scheme $s has no core identifier scheme")
        case other =>
          Left(
            s"decision ${d.decisionId.value}: EXACT_ID with identifier matches " +
              s"[${other.mkString(",")}] (exactly one required)"
          )

  private def other(d: DecisionFacts, ref: String): Option[String] =
    if d.sourceId.value == ref then Some(d.targetId.value)
    else if d.targetId.value == ref then Some(d.sourceId.value)
    else None

  private def counts(keys: Vector[Vector[String]]): Vector[CountRow] =
    keys
      .groupBy(identity)
      .toVector
      .map((k, xs) => CountRow(k, xs.size))
      .sortBy(_.key.mkString("\u0001"))(using ord)

  /** Result of the outcome analysis of one dataset. */
  private final case class Analysis(
      outcomeOf: Map[String, UpstreamRefOutcome],
      counts: Vector[(UpstreamRefOutcome, Long)],
      diagnostics: Vector[CountRow],
      clusterOf: Map[String, String]
  )

  /** Classifies every considered reference. `clusters`: output cluster key -> member refs (all
    * kinds); `considered`: the non-DBLP references of the dataset; `anchored`: the references that
    * make a cluster an output cluster (a DBLP work, a DBLP mention).
    */
  private def analyse(
      dataset: UpstreamDataset,
      decisions: Vector[DecisionFacts],
      violations: Vector[ClusterViolation],
      clusters: Map[String, Set[String]],
      considered: String => Boolean,
      anchored: String => Boolean
  ): Either[Vector[String], Analysis] =
    val p = dataset.prefix
    val errs = Vector.newBuilder[String]
    val byId = decisions.map(d => d.decisionId.value -> d).toMap
    val blocked = mutable.Map.empty[String, Vector[String]]
    violations.foreach { v =>
      byId.get(v.decisionId) match
        case None =>
          errs += s"$p: violation ${v.violationId} names unknown decision ${v.decisionId}"
        case Some(d) if d.decision != Accepted =>
          errs += s"$p: violation ${v.violationId} names a ${d.decision} decision"
        case Some(_) =>
          val known = blocked.getOrElse(v.decisionId, Vector.empty)
          blocked.update(v.decisionId, known :+ v.constraint.toString)
    }
    val refClusters: Map[String, Set[String]] = clusters.toVector
      .flatMap((k, ms) => ms.toVector.map(_ -> k))
      .groupMap(_._1)(_._2)
      .view
      .mapValues(_.toSet)
      .toMap
    val clusterOf = refClusters.collect { case (r, ks) if ks.size == 1 => r -> ks.head }

    // the components of the applied ACCEPTED decisions (ACCEPTED minus constraint-blocked);
    // stack-safe union-find (a long chain of links never recurses)
    val components = Components.of(
      decisions
        .filter(d => d.decision == Accepted && !blocked.contains(d.decisionId.value))
        .map(d => (d.sourceId.value, d.targetId.value))
    )
    val comps: Map[String, Set[String]] = components.components
    def compOf(r: String): Set[String] = components.componentOf(r)
    clusters.toVector.sortBy(_._1)(using ord).foreach { (k, ms) =>
      ms.toVector.sorted(using ord).find(m => compOf(m) != ms).foreach { m =>
        errs += s"$p: output cluster $k differs from the component of its applied ACCEPTED " +
          s"decisions at $m (${compOf(m).size} connected, ${ms.size} members)"
      }
    }
    val emitted = clusters.values.flatten.toSet
    val orphan = comps.values.toVector.filter(c => c.size > 1 && !c.exists(emitted))
    orphan.filter(_.exists(anchored)).foreach { c =>
      errs += s"$p: an anchored cluster is missing from the output: " +
        c.toVector.sorted(using ord).mkString(", ")
    }
    val sourceOnly = orphan.filterNot(_.exists(anchored))
    val sourceOnlyRefs = sourceOnly.flatten.filter(considered).toSet

    val named = mutable.Map.empty[String, Vector[DecisionFacts]]
    decisions.foreach(d =>
      Vector(d.sourceId.value, d.targetId.value).distinct.foreach(r =>
        named.update(r, named.getOrElse(r, Vector.empty) :+ d)
      )
    )
    val refs =
      (refClusters.keys.filter(considered) ++ named.keys.filter(considered)).toVector.distinct
        .sorted(using ord)
    val outcomeOf = mutable.Map.empty[String, UpstreamRefOutcome]
    val diag = Vector.newBuilder[Vector[String]]
    refs.foreach { ref =>
      val ds = named.getOrElse(ref, Vector.empty)
      val acc = ds.filter(_.decision == Accepted)
      val blockedBy = acc
        .flatMap(d => blocked.getOrElse(d.decisionId.value, Vector.empty))
        .distinct
        .sorted(using ord)
      val targets = acc.flatMap(d => other(d, ref)).flatMap(clusterOf.get).distinct.size
      val conflicts = ds.count(_.decision == MatchOutcome.CONFLICT)
      val memberships = refClusters.get(ref).fold(0)(_.size)
      UpstreamRefOutcome.classify(memberships, blockedBy.nonEmpty, targets, conflicts) match
        case Left(e)  => errs += s"$p $ref: $e"
        case Right(o) =>
          outcomeOf.update(ref, o)
          o match
            case UpstreamRefOutcome.CLUSTER_CONSTRAINT_BLOCKED =>
              blockedBy.foreach(c => diag += Vector(p, o.toString, s"constraint:$c"))
            case UpstreamRefOutcome.LINKED =>
              blockedBy.foreach(c => diag += Vector(p, o.toString, s"also-blocked:$c"))
            case UpstreamRefOutcome.UNMATCHED =>
              val outs = ds.map(_.decision.toString).distinct.sorted(using ord)
              diag += Vector(
                p,
                o.toString,
                if outs.isEmpty then "decisions:none" else s"decisions:${outs.mkString("+")}"
              )
            case _ => ()
          if sourceOnlyRefs(ref) then diag += Vector(p, o.toString, "source-only-cluster")
    }
    sourceOnly.foreach(_ => diag += Vector(p, "SOURCE_ONLY_CLUSTERS"))
    // the decision-level view (measured, not a target): where the endpoints of each ACCEPTED and
    // CONFLICT decision actually are
    decisions
      .filter(d => d.decision == Accepted || d.decision == MatchOutcome.CONFLICT)
      .foreach { d =>
        val a = clusterOf.get(d.sourceId.value)
        val b = clusterOf.get(d.targetId.value)
        val where =
          if blocked.contains(d.decisionId.value) then "constraint-blocked"
          else if a.nonEmpty && a == b then "same-cluster"
          else if a.nonEmpty && b.nonEmpty then "different-clusters"
          else "endpoint-without-output-cluster"
        diag += Vector(p, "DECISION", d.decision.toString, where)
      }
    val errors = errs.result()
    if errors.nonEmpty then Left(errors)
    else
      val byOutcome = outcomeOf.values.groupBy(identity).view.mapValues(_.size.toLong).toMap
      Right(
        Analysis(
          outcomeOf.toMap,
          UpstreamRefOutcome.values.toVector.map(o => o -> byOutcome.getOrElse(o, 0L)),
          counts(diag.result()),
          clusterOf
        )
      )

  private def dups(xs: Vector[String]): Vector[String] =
    xs.groupBy(identity).collect { case (k, v) if v.size > 1 => k }.toVector.sorted(using ord)

  private def isSourceWork(ref: String): Boolean =
    SourceRecordId
      .parse(ref)
      .toOption
      .exists(id => WorkLink.LinkedSources.exists(_.namespace == id.namespace))

  private def isDblpWork(ref: String): Boolean =
    SourceRecordId.parse(ref).toOption.exists(_.namespace == SourceType.DBLP.namespace)

  private def finish[T](
      rows: Vector[T],
      linked: Set[String],
      refOf: T => String,
      a: Analysis,
      extra: Vector[CountRow]
  ): Either[Vector[String], Projected[T]] =
    val rowRefs = rows.map(refOf)
    val linkedByClassify = a.outcomeOf.collect { case (r, UpstreamRefOutcome.LINKED) => r }.toSet
    val errs = Vector.newBuilder[String]
    if rowRefs.toSet != linkedByClassify || rowRefs.size != linkedByClassify.size then
      errs += s"rows (${rowRefs.size}) are not exactly the LINKED references " +
        s"(${linkedByClassify.size})"
    if linked != linkedByClassify then errs += "member references differ from LINKED references"
    val e = errs.result()
    if e.nonEmpty then Left(e) else Right(Projected(rows, a.counts, a.diagnostics ++ extra))

  /** work-link-v1 rows of a verified ER WORK run. */
  def works(run: ErRun, runId: RunId): Either[Vector[String], Projected[WorkLink]] =
    val p = UpstreamDataset.WORK_LINK.prefix
    val erRunId = run.manifest.runId
    val structure = Vector.newBuilder[String]
    dups(run.workClusters.map(_.workId)).foreach(w => structure += s"$p: duplicate work $w")
    run.workClusters.foreach { w =>
      val at = s"$p: work cluster ${w.workId}"
      if w.members.filter(_.refKind == RefKind.DBLP_WORK).map(_.ref) != Vector(w.workId) then
        structure += s"$at: the DBLP_WORK member must be exactly the workId"
      w.members.foreach { m =>
        m.refKind match
          case RefKind.DBLP_WORK   => ()
          case RefKind.SOURCE_WORK =>
            if !isSourceWork(m.ref) then structure += s"$at: ${m.ref} is not a source work"
          case k => structure += s"$at: member ${m.ref} has kind $k"
      }
      dups(w.members.map(_.ref)).foreach(r => structure += s"$at: duplicate member $r")
    }
    run.decisions.foreach { d =>
      Vector(d.sourceId.value, d.targetId.value)
        .filterNot(r => isSourceWork(r) || isDblpWork(r))
        .foreach(r => structure += s"$p: decision ${d.decisionId.value} names $r")
    }
    val s = structure.result()
    if s.nonEmpty then return Left(s)

    val clusters = run.workClusters.map(w => w.workId -> w.members.map(_.ref).toSet).toMap
    analyse(
      UpstreamDataset.WORK_LINK,
      run.decisions,
      run.violations,
      clusters,
      isSourceWork,
      isDblpWork
    ).flatMap { a =>
      // the full decisions that cluster rows name as joinedBy (ErRun.joined)
      val byId = run.joined
      val errs = Vector.newBuilder[String]
      val rows = for
        w <- run.workClusters
        m <- w.members if m.refKind == RefKind.SOURCE_WORK
        link <- {
          val at = s"$p: work cluster ${w.workId} member ${m.ref}"
          val built = for
            jb <- m.joinedBy.toRight("no joinedBy")
            d <- byId.get(jb).toRight(s"joinedBy $jb is not a decision of run ${erRunId.value}")
            workId <- WorkId.parse(w.workId)
            ref <- SourceRecordId.parse(m.ref)
            source <- WorkLink.LinkedSources
              .find(_.namespace == ref.namespace)
              .toRight(s"${m.ref} is not an OpenAlex or Crossref work")
            path <- pathOf(d)
            scheme <- schemeOf(d, path)
          yield
            val l = WorkLink(
              linkId = WorkLinkId.of(workId, ref, w.policyVersion),
              workId = workId,
              linkedRef = ref,
              linkedSource = source,
              matchDecisionId = d.decisionId,
              decision = d.decision,
              decisionConfidence = d.confidence,
              matchPath = path,
              identifierScheme = scheme,
              clusterIdentityStatus = w.identityStatus,
              clusterIdentityConfidence = w.identityConfidence,
              policyVersion = w.policyVersion,
              erRunId = erRunId,
              provenance = provenance(erRunId, d.decisionId, w.policyVersion, runId)
            )
            val findings = WorkLink.validate(l) ++
              WorkLink.checkDecision(l, d, w.members.map(_.ref).toSet + w.workId)
            (l, findings)
          built match
            case Left(e) =>
              errs += s"$at: $e"
              None
            case Right((l, Vector())) => Some(l)
            case Right((_, fs))       =>
              fs.foreach(f => errs += s"$at: $f")
              None
        }
      yield link
      WorkLink.checkTable(rows).foreach(f => errs += s"$p: $f")
      val e = errs.result()
      if e.nonEmpty then Left(e)
      else
        val sorted = rows.sortBy(_.linkId.value)(using ord)
        val extra = counts(
          sorted.flatMap(l =>
            Vector(
              Vector(p, "ROWS", s"clusterIdentityStatus:${l.clusterIdentityStatus}"),
              Vector(p, "ROWS", s"matchPath:${l.matchPath}"),
              Vector(p, "ROWS", s"identifierScheme:${l.identifierScheme.fold("none")(_.toString)}"),
              Vector(p, "ROWS", s"linkedSource:${l.linkedSource}")
            )
          )
        )
        val members = run.workClusters
          .flatMap(_.members.filter(_.refKind == RefKind.SOURCE_WORK).map(_.ref))
          .toSet
        finish(sorted, members, _.linkedRef.value, a, extra)
    }

  private def refKindOf(ref: String): Option[RefKind] =
    StableRef.parse(ref).toOption.flatMap(SourceRefs.classify).collect {
      case RefTarget.Mention(_)         => RefKind.DBLP_MENTION
      case RefTarget.SourceAuthor(_, _) => RefKind.SOURCE_AUTHOR
      case RefTarget.Person(_)          => RefKind.SOURCE_PERSON
    }

  /** source-ref-membership-v1 rows of a verified ER RESEARCHER run. */
  def researchers(
      run: ErRun,
      runId: RunId
  ): Either[Vector[String], Projected[SourceRefMembership]] =
    val p = UpstreamDataset.SOURCE_REF_MEMBERSHIP.prefix
    val erRunId = run.manifest.runId
    val structure = Vector.newBuilder[String]
    dups(run.canonical.map(_.researcherId.value)).foreach(r =>
      structure += s"$p: duplicate canonical researcher $r"
    )
    dups(run.canonical.flatMap(_.memberMentionIds.map(_.value))).foreach(m =>
      structure += s"$p: mention $m is listed by more than one canonical researcher"
    )
    val canonicalById = run.canonical.map(c => c.researcherId.value -> c).toMap
    dups(run.members.map(m => s"${m.researcherId} ${m.ref}")).foreach(k =>
      structure += s"$p: duplicate member row $k"
    )
    run.members.foreach { m =>
      if !canonicalById.contains(m.researcherId) then
        structure += s"$p: member ${m.ref} names unknown researcher ${m.researcherId}"
      if !refKindOf(m.ref).contains(m.refKind) then
        structure += s"$p: member ${m.ref} has kind ${m.refKind}, which does not match the ref"
    }
    val byResearcher = run.members.groupBy(_.researcherId)
    run.canonical.foreach { c =>
      val rows = byResearcher.getOrElse(c.researcherId.value, Vector.empty)
      if rows.isEmpty then structure += s"$p: researcher ${c.researcherId.value} has no members"
      val mentions = rows.filter(_.refKind == RefKind.DBLP_MENTION).map(_.ref).toSet
      if mentions != c.memberMentionIds.map(_.value).toSet then
        structure += s"$p: researcher ${c.researcherId.value}: DBLP_MENTION members differ from " +
          "memberMentionIds"
    }
    run.decisions.foreach { d =>
      Vector(d.sourceId.value, d.targetId.value).filter(refKindOf(_).isEmpty).foreach { r =>
        structure += s"$p: decision ${d.decisionId.value} names $r"
      }
    }
    val s = structure.result()
    if s.nonEmpty then return Left(s)

    val isMember = (r: String) =>
      refKindOf(r).exists(k => k == RefKind.SOURCE_AUTHOR || k == RefKind.SOURCE_PERSON)
    val clusters = byResearcher.view.mapValues(_.map(_.ref).toSet).toMap
    analyse(
      UpstreamDataset.SOURCE_REF_MEMBERSHIP,
      run.decisions,
      run.violations,
      clusters,
      isMember,
      r => refKindOf(r).contains(RefKind.DBLP_MENTION)
    ).flatMap { a =>
      // the full decisions that cluster rows name as joinedBy (ErRun.joined)
      val byId = run.joined
      val errs = Vector.newBuilder[String]
      val built = run.members.filter(m => isMember(m.ref)).flatMap { m =>
        val at = s"$p: member ${m.ref} of ${m.researcherId}"
        val r = for
          jb <- m.joinedBy.toRight("no joinedBy")
          d <- byId.get(jb).toRight(s"joinedBy $jb is not a decision of run ${erRunId.value}")
          rid <- ResearcherId.parse(m.researcherId)
          ref <- StableRef.parse(m.ref)
          src <- SourceRecordId.parse(m.sourceRecordId)
          c <- canonicalById.get(m.researcherId).toRight("no canonical researcher")
          kp <- SourceRefs.classify(ref) match
            case Some(RefTarget.SourceAuthor(_, pos)) =>
              Right((SourceRefKind.SOURCE_AUTHOR, Some(pos)))
            case Some(RefTarget.Person(_)) => Right((SourceRefKind.SOURCE_PERSON, None))
            case _                         => Left("not a source-author or orcid-record ref")
        yield (
          SourceRefMembership(
            membershipId = SourceRefMembershipId.of(rid, ref, m.policyVersion),
            researcherId = rid,
            ref = ref,
            refKind = kp._1,
            sourceRecordId = src,
            position = kp._2,
            joinedBy = d.decisionId,
            researcherIdentityStatus = c.identityStatus,
            researcherIdentityConfidence = c.identityConfidence,
            policyVersion = m.policyVersion,
            erRunId = erRunId,
            provenance = provenance(erRunId, d.decisionId, m.policyVersion, runId)
          ),
          d
        )
        r match
          case Left(e) =>
            errs += s"$at: $e"
            None
          case Right(x) => Some(x)
      }
      val rows = built.map(_._1)
      val mentionOwner = run.canonical
        .flatMap(c => c.memberMentionIds.map(_.value -> c.researcherId))
        .toMap
      CounterpartLookup.membershipIndex(rows) match
        case Left(e)      => errs += s"$p: $e"
        case Right(index) =>
          val owner = CounterpartLookup.of(
            m => mentionOwner.get(m.value),
            r => index.get(r.value),
            _ => false
          )
          built.foreach { (m, d) =>
            val fs =
              SourceRefMembership.validate(m) ++ SourceRefMembership.checkJoinedBy(m, d, owner)
            fs.foreach(f => errs += s"$p: member ${m.ref.value}: $f")
          }
      SourceRefMembership.checkTable(rows).foreach(f => errs += s"$p: $f")
      val e = errs.result()
      if e.nonEmpty then Left(e)
      else
        val sorted = rows.sortBy(_.membershipId.value)(using ord)
        val extra = counts(
          sorted.flatMap(m =>
            Vector(
              Vector(p, "ROWS", s"researcherIdentityStatus:${m.researcherIdentityStatus}"),
              Vector(p, "ROWS", s"refKind:${m.refKind}")
            )
          ) ++ run.members
            .filter(_.refKind == RefKind.DBLP_MENTION)
            .map(_ => Vector(p, "DROPPED", "DBLP_MENTION-member-rows"))
        )
        finish(sorted, run.members.map(_.ref).filter(isMember).toSet, _.ref.value, a, extra)
    }
