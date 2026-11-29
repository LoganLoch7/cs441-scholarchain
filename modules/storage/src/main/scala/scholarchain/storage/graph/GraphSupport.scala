package scholarchain.storage.graph

import scholarchain.core.id.{CoauthorEdgeId, CodePointOrder, ResearcherId}
import scholarchain.core.model.{
  AuthorMentionNode,
  AuthoredEdge,
  CoauthorEdgeSupport,
  CoauthoredWithEdge,
  GraphEdgeEvidence,
  GraphEdgeV2,
  Institution,
  ResearcherNode,
  Topic,
  Venue,
  WorkNode
}
import scholarchain.core.port.{GraphRunInfo, GraphStore, PortError}

/** The rows of one served graph: the accepted core records, unchanged. The in-memory graph serves
  * them directly; the Neptune emulator (tests) and the bulk-loader CSV (step S2) derive the
  * property graph from the same rows through `NeptuneGraphModel`.
  */
final case class GraphData(
    info: GraphRunInfo,
    researchers: Vector[ResearcherNode] = Vector.empty,
    works: Vector[WorkNode] = Vector.empty,
    authorMentions: Vector[AuthorMentionNode] = Vector.empty,
    venues: Vector[Venue] = Vector.empty,
    institutions: Vector[Institution] = Vector.empty,
    topics: Vector[Topic] = Vector.empty,
    authored: Vector[AuthoredEdge] = Vector.empty,
    coauthored: Vector[CoauthoredWithEdge] = Vector.empty,
    support: Vector[CoauthorEdgeSupport] = Vector.empty,
    relations: Vector[GraphEdgeV2] = Vector.empty,
    evidence: Vector[GraphEdgeEvidence] = Vector.empty
)

/** The bounded breadth-first path expansion of `GraphStore.shortestPath`, shared by the Neptune
  * adapter and the in-memory graph (Neptune openCypher has no shortest-path function, FACT-SHEET
  * section 2), so both answer alike: the same levels, the same budget accounting, the same choice
  * among several shortest paths.
  *
  * LEVELS. Level 1 expands `from`; level `k` expands the researchers first reached at level `k - 1`
  * (each researcher is expanded at most once). The frontier of a level is expanded in chunks of at
  * most [[FrontierChunk]] IDs, in code-point order. The search stops at the first level that
  * reaches `to` (that level is the shortest distance) or after `maxHops` levels.
  *
  * BUDGET. Every edge row an expansion returns counts against the budget, repeats included (an edge
  * between two frontier researchers is returned once per end). `expand(chunk, atLeast)` must return
  * every edge of the chunk when there are fewer than `atLeast`, and at least `atLeast` rows
  * otherwise; the search asks for `remaining + 1`, so receiving more than `remaining` rows proves
  * the budget is exhausted and ends the call with `GraphStore.budgetExceeded` (never `None`).
  *
  * DETERMINISM. Within a level, edge rows are taken in (edgeId, fromId) code-point order and a
  * researcher keeps the FIRST edge that reaches it.
  */
object PathSearch:
  val FrontierChunk = 100

  /** One expanded edge: `from` is the frontier researcher, `to` its neighbour. */
  final case class Step(from: ResearcherId, to: ResearcherId, edgeId: CoauthorEdgeId)

  private val stepOrdering: Ordering[Step] = (a: Step, b: Step) =>
    val byEdge = CodePointOrder.compare(a.edgeId.value, b.edgeId.value)
    if byEdge != 0 then byEdge else CodePointOrder.compare(a.from.value, b.from.value)

  /** The researchers and edges of a shortest path, None when the completed search found none. */
  def shortest(from: ResearcherId, to: ResearcherId, maxHops: Int, budget: Int)(
      expand: (Vector[ResearcherId], Int) => Either[PortError, Vector[Step]]
  ): Either[PortError, Option[(Vector[ResearcherId], Vector[CoauthorEdgeId])]] =
    if from == to then Right(Some((Vector(from), Vector.empty)))
    else
      var remaining = budget
      var visited = Set(from)
      var parent = Map.empty[ResearcherId, Step]
      var frontier = Vector(from)
      var level = 0
      var failure: Option[PortError] = None
      while failure.isEmpty && !parent.contains(to) && level < maxHops && frontier.nonEmpty do
        level += 1
        var steps = Vector.empty[Step]
        val chunks = frontier.sortBy(_.value)(using CodePointOrder.ordering).grouped(FrontierChunk)
        while failure.isEmpty && chunks.hasNext do
          val chunk = chunks.next()
          expand(chunk, remaining + 1) match
            case Left(e)     => failure = Some(e)
            case Right(rows) =>
              if rows.size > remaining then failure = Some(GraphStore.budgetExceeded)
              else if rows.exists(s => !chunk.contains(s.from)) then
                failure = Some(PortError.Malformed("a path expansion row is outside its frontier"))
              else
                remaining -= rows.size
                steps = steps ++ rows
        var next = Vector.empty[ResearcherId]
        if failure.isEmpty then
          steps.sorted(using stepOrdering).foreach { s =>
            if !visited(s.to) then
              visited += s.to
              parent += (s.to -> s)
              next = next :+ s.to
          }
        frontier = next
      failure match
        case Some(e) => Left(e)
        case None    =>
          if !parent.contains(to) then Right(None)
          else
            var researchers = Vector(to)
            var edges = Vector.empty[CoauthorEdgeId]
            var at = to
            while at != from do
              val s = parent(at)
              researchers = s.from +: researchers
              edges = s.edgeId +: edges
              at = s.from
            Right(Some((researchers, edges)))
