package scholarchain.core.model

import scholarchain.core.id.{AuthorMentionId, CanonicalPair, CodePointOrder, ResearcherId, WorkId}
import scholarchain.core.time.WindowKey

/** Pure reference (oracle) implementation of the D1 / D6 / D7 population and formula rules for
  * small inputs. Spark computes the same quantities with DataFrames; tests compare against this. It
  * is not a distributed algorithm and must not be used on full datasets.
  */
object CollaborationReference:
  /** One mention of a work and its resolution (None = UNRESOLVED). */
  final case class Mention(mentionId: AuthorMentionId, researcherId: Option[ResearcherId])

  /** One canonical work (one per workId) with its valid year, if any. */
  final case class Work(workId: WorkId, year: Option[Int], mentions: Vector[Mention])

  /** Per-work deduplicated team: R(w) (code-point order), U(w) (code-point order), and the number
    * of extra mentions resolving to an already counted researcher.
    */
  final case class Team(
      resolved: Vector[ResearcherId],
      unresolved: Vector[AuthorMentionId],
      duplicateResolvedMentions: Int
  ):
    def teamObserved: Int = resolved.size + unresolved.size

  def team(w: Work): Team =
    val resolvedMentions = w.mentions.flatMap(_.researcherId)
    val resolved = resolvedMentions.distinct.sortBy(_.value)(using CodePointOrder.ordering)
    val unresolved = w.mentions
      .filter(_.researcherId.isEmpty)
      .map(_.mentionId)
      .distinct
      .sortBy(_.value)(using CodePointOrder.ordering)
    Team(resolved, unresolved, resolvedMentions.size - resolved.size)

  final case class ResearcherTotals(
      publicationCount: Long,
      coauthorOccurrencesObserved: Long,
      coauthorOccurrencesResolved: Long,
      unresolvedMentionContribution: Long,
      maximumCoauthorsObserved: Long,
      maximumCoauthorsResolved: Long,
      maximumTeamWorkIds: Vector[WorkId],
      cappedWorkCount: Long,
      cappedResolvedCoauthorOccurrences: Long,
      distinctResolvedCoauthors: Long,
      weightedDegree: Long
  )

  final case class Result(
      worksInWindow: Long,
      excludedUnknownYear: Long,
      worksOutsideWindow: Long,
      cappedWorks: Vector[WorkId],
      researchers: Map[ResearcherId, ResearcherTotals],
      /** Supporting (workId, year) of each canonical pair, workId in code-point order. */
      edges: Map[CanonicalPair, Vector[(WorkId, Int)]]
  )

  def compute(works: Vector[Work], window: WindowKey, maxPairExpansionTeamSize: Int): Result =
    require(works.map(_.workId).distinct.size == works.size, "works must be canonical")
    val inWindow = works.filter(w => window.includes(w.year))
    val unknown = works.count(_.year.isEmpty).toLong
    val teams = inWindow.map(w => (w, team(w)))
    val capped = teams.collect {
      case (w, t) if !PairRules.pairExpansionAllowed(t.resolved.size, maxPairExpansionTeamSize) =>
        w.workId
    }
    val cappedSet = capped.toSet
    val edges: Map[CanonicalPair, Vector[(WorkId, Int)]] = teams
      .filterNot((w, _) => cappedSet(w.workId))
      .flatMap { (w, t) =>
        for
          i <- t.resolved.indices
          j <- (i + 1) until t.resolved.size
          pair <- CanonicalPair.of(t.resolved(i), t.resolved(j))
        yield pair -> (w.workId, w.year.get)
      }
      .groupMap(_._1)(_._2)
      .view
      .mapValues(_.distinct.sortBy(_._1.value)(using CodePointOrder.ordering))
      .toMap
    val neighbours: Map[ResearcherId, Vector[(ResearcherId, Long)]] = edges.toVector
      .flatMap((p, ws) => Vector(p.a -> (p.b, ws.size.toLong), p.b -> (p.a, ws.size.toLong)))
      .groupMap(_._1)(_._2)
    val researchers = teams
      .flatMap((w, t) => t.resolved.map(r => r -> (w, t)))
      .groupMap(_._1)(_._2)
      .map { (r, ws) =>
        val observed = ws.map((_, t) => (t.teamObserved - 1).toLong)
        val resolved = ws.map((_, t) => (t.resolved.size - 1).toLong)
        val maxObserved = observed.max
        val cappedOfR = ws.filter((w, _) => cappedSet(w.workId))
        val ns = neighbours.getOrElse(r, Vector.empty)
        r -> ResearcherTotals(
          publicationCount = ws.size.toLong,
          coauthorOccurrencesObserved = observed.sum,
          coauthorOccurrencesResolved = resolved.sum,
          unresolvedMentionContribution = ws.map((_, t) => t.unresolved.size.toLong).sum,
          maximumCoauthorsObserved = maxObserved,
          maximumCoauthorsResolved = resolved.max,
          maximumTeamWorkIds = ws
            .collect { case (w, t) if t.teamObserved - 1 == maxObserved => w.workId }
            .sortBy(_.value)(using CodePointOrder.ordering),
          cappedWorkCount = cappedOfR.size.toLong,
          cappedResolvedCoauthorOccurrences =
            cappedOfR.map((_, t) => (t.resolved.size - 1).toLong).sum,
          distinctResolvedCoauthors = ns.size.toLong,
          weightedDegree = ns.map(_._2).sum
        )
      }
    Result(
      worksInWindow = inWindow.size.toLong,
      excludedUnknownYear = unknown,
      worksOutsideWindow = works.size.toLong - inWindow.size - unknown,
      cappedWorks = capped.sortBy(_.value)(using CodePointOrder.ordering),
      researchers = researchers,
      edges = edges
    )
