package scholarchain.hadoop.pairs

import scholarchain.core.model.{CoauthorPairCandidate, PairRules, PublicationTeam}

/** Unordered coauthor pair expansion of one publication team (before entity resolution).
  *
  * A team of n mentions yields the n(n-1)/2 pairs (i, j), 1 <= i < j <= n, in lexicographic order
  * of author positions, each referring to mention IDs only: no researcher ID is created. Whether a
  * team is expanded at all is the core rule `PairRules.pairExpansionAllowed` with the core
  * configuration `ingestion.maxPairExpansionTeamSize`; a larger team is NOT expanded (never
  * partially): the caller writes an oversize record and counts the pairs not emitted.
  */
object PairExpansion:
  enum Plan:
    case Expand(pairCount: Long)
    case Oversize(teamSize: Int, wouldEmit: Long)

  def plan(teamSize: Int, maxPairExpansionTeamSize: Int): Plan =
    if PairRules.pairExpansionAllowed(teamSize, maxPairExpansionTeamSize) then
      Plan.Expand(PairRules.pairCount(teamSize))
    else Plan.Oversize(teamSize, PairRules.pairCount(teamSize))

  /** Lazily, the position pairs (i, j) with 1 <= i < j <= n. */
  def positionPairs(n: Int): Iterator[(Int, Int)] =
    for
      i <- Iterator.range(1, n + 1)
      j <- Iterator.range(i + 1, n + 1)
    yield (i, j)

  /** Lazily, the pair candidates of a team, with provenance step `step` (source lineage kept). */
  def pairs(team: PublicationTeam, step: String): Iterator[CoauthorPairCandidate] =
    val prov = team.provenance.copy(step = step)
    val members = team.memberMentionIds
    positionPairs(members.size).map { (i, j) =>
      CoauthorPairCandidate(
        workId = team.workId,
        year = team.year,
        mentionA = members(i - 1),
        positionA = i,
        mentionB = members(j - 1),
        positionB = j,
        provenance = prov
      )
    }
