package scholarchain.storage.memory

import scholarchain.core.enums.EdgeClass
import scholarchain.core.id.{AuthorMentionId, CoauthorEdgeId, CodePointOrder, GraphEdgeIdV2}
import scholarchain.core.id.{ResearcherId, StableRef, WorkId}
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
import scholarchain.core.port.{GraphPathFact, GraphRunInfo, GraphStore, PortError, Retrieved}
import scholarchain.core.time.WindowKey
import scholarchain.storage.aws.Ticker
import scholarchain.storage.graph.{GraphData, PathSearch}
import scholarchain.storage.neptune.{NeptuneGraphModel, NeptuneGraphStore}
import scholarchain.storage.neptune.CypherTemplates as T

/** In-memory [[GraphStore]] over the rows of one [[GraphData]] (dry runs and tests). It uses the
  * same core bound helpers, the same template IDs, the same orders, the same name normalisation and
  * the same [[PathSearch]] as the Neptune adapter, so both answer every contract case alike.
  * Immutable after construction.
  */
final class InMemoryGraph private (
    data: GraphData,
    graphLimit: Int,
    expansionBudget: Int,
    ticker: Ticker
) extends GraphStore:
  private val run = data.info.graphRunId

  private def by[R](key: R => String): Ordering[R] =
    (a: R, b: R) => CodePointOrder.compare(key(a), key(b))

  private def byIds[I, R](templateId: String, ids: Vector[I], all: Vector[R])(
      idOf: R => I
  ): Either[PortError, Retrieved[R]] =
    val started = ticker.nanos()
    GraphStore.requireIds(ids).map { asked =>
      val index = all.map(r => idOf(r) -> r).toMap
      Retrieved(
        asked.flatMap(index.get),
        templateId,
        run,
        truncated = false,
        Ticker.elapsedMs(started, ticker.nanos())
      )
    }

  private def listed[R](templateId: String, limit: Int, ordering: Ordering[R])(
      rows: => Vector[R]
  ): Either[PortError, Retrieved[R]] =
    val started = ticker.nanos()
    GraphStore.requireLimit(limit, graphLimit).map { bound =>
      Retrieved.bounded(
        rows.sorted(using ordering),
        bound,
        templateId,
        run,
        Ticker.elapsedMs(started, ticker.nanos())
      )
    }

  private def perEdge[I, R](
      templateId: String,
      edgeIds: Vector[I],
      limitPerEdge: Int,
      ordering: Ordering[R],
      all: Vector[R]
  )(edgeOf: R => I): Either[PortError, Retrieved[R]] =
    val started = ticker.nanos()
    for
      asked <- GraphStore.requireIds(edgeIds)
      bound <- GraphStore.requireLimit(limitPerEdge, graphLimit)
    yield
      val groups = asked.map(id => all.filter(r => edgeOf(r) == id).sorted(using ordering))
      Retrieved(
        groups.flatMap(_.take(bound)),
        templateId,
        run,
        truncated = groups.exists(_.size > bound),
        Ticker.elapsedMs(started, ticker.nanos())
      )

  def graphRun(): Either[PortError, GraphRunInfo] = Right(data.info)

  def researchers(ids: Vector[ResearcherId]): Either[PortError, Retrieved[ResearcherNode]] =
    byIds(T.Researchers.id, ids, data.researchers)(_.researcherId)

  def researchersByName(
      normalizedName: String,
      limit: Int
  ): Either[PortError, Retrieved[ResearcherNode]] =
    GraphStore.requireName(normalizedName).flatMap { name =>
      listed(T.ResearchersByName.id, limit, by[ResearcherNode](_.researcherId.value)) {
        data.researchers
          .filter(r => NeptuneGraphModel.normalizedResearcherName(r.displayName) == name)
      }
    }

  def works(ids: Vector[WorkId]): Either[PortError, Retrieved[WorkNode]] =
    byIds(T.Works.id, ids, data.works)(_.workId)

  def authorMentions(
      ids: Vector[AuthorMentionId]
  ): Either[PortError, Retrieved[AuthorMentionNode]] =
    byIds(T.AuthorMentions.id, ids, data.authorMentions)(_.mentionId)

  def venues(ids: Vector[StableRef]): Either[PortError, Retrieved[Venue]] =
    byIds(T.Venues.id, ids, data.venues)(_.venueId)

  def institutions(ids: Vector[StableRef]): Either[PortError, Retrieved[Institution]] =
    byIds(T.Institutions.id, ids, data.institutions)(_.institutionId)

  def topics(ids: Vector[StableRef]): Either[PortError, Retrieved[Topic]] =
    byIds(T.Topics.id, ids, data.topics)(_.topicId)

  def authoredBy(fromId: StableRef, limit: Int): Either[PortError, Retrieved[AuthoredEdge]] =
    listed(T.AuthoredBy.id, limit, by[AuthoredEdge](_.edgeId.value)) {
      data.authored.filter(_.fromId == fromId)
    }

  def authorsOf(workId: WorkId, limit: Int): Either[PortError, Retrieved[AuthoredEdge]] =
    listed(T.AuthorsOf.id, limit, by[AuthoredEdge](_.edgeId.value)) {
      data.authored.filter(_.workId == workId)
    }

  private def edgesOf(id: ResearcherId, window: WindowKey): Vector[CoauthoredWithEdge] =
    data.coauthored.filter { e =>
      e.windowKey == window && (e.researcherA == id || e.researcherB == id)
    }

  def coauthorEdges(
      id: ResearcherId,
      window: WindowKey,
      limit: Int
  ): Either[PortError, Retrieved[CoauthoredWithEdge]] =
    listed(T.CoauthorEdges.id, limit, GraphStore.edgeOrdering)(edgesOf(id, window))

  def coauthorEdge(
      a: ResearcherId,
      b: ResearcherId,
      window: WindowKey
  ): Either[PortError, Option[CoauthoredWithEdge]] =
    if a == b then Right(None)
    else
      val found = edgesOf(a, window).filter(e => Set(e.researcherA, e.researcherB) == Set(a, b))
      if found.size > 1 then Left(PortError.Malformed("a graph row does not answer the query"))
      else Right(found.headOption)

  def edgeSupport(
      edgeIds: Vector[CoauthorEdgeId],
      limitPerEdge: Int
  ): Either[PortError, Retrieved[CoauthorEdgeSupport]] =
    perEdge(
      T.EdgeSupport.id,
      edgeIds,
      limitPerEdge,
      by[CoauthorEdgeSupport](_.workId.value),
      data.support
    )(_.edgeId)

  def relations(
      fromId: StableRef,
      edgeType: EdgeClass,
      limit: Int
  ): Either[PortError, Retrieved[GraphEdgeV2]] =
    GraphStore.requireRelationType(edgeType).flatMap { relation =>
      val template = if relation == EdgeClass.AFFILIATED_WITH then T.AffiliatedWith else T.HasTopic
      listed(template.id, limit, by[GraphEdgeV2](_.edgeId.value)) {
        data.relations.filter(e => e.fromId == fromId && e.edgeType == relation)
      }
    }

  def edgeEvidence(
      edgeIds: Vector[GraphEdgeIdV2],
      limitPerEdge: Int
  ): Either[PortError, Retrieved[GraphEdgeEvidence]] =
    perEdge(
      T.EdgeEvidence.id,
      edgeIds,
      limitPerEdge,
      by[GraphEdgeEvidence](_.evidenceId.value),
      data.evidence
    )(_.edgeId)

  def worksPublishedIn(venueId: StableRef, limit: Int): Either[PortError, Retrieved[WorkNode]] =
    listed(T.WorksPublishedIn.id, limit, by[WorkNode](_.workId.value)) {
      data.works.filter(_.venueId.contains(venueId))
    }

  def shortestPath(
      from: ResearcherId,
      to: ResearcherId,
      maxHops: Int,
      window: WindowKey
  ): Either[PortError, Option[GraphPathFact]] =
    GraphStore.requireHops(maxHops).flatMap { hops =>
      PathSearch
        .shortest(from, to, hops, expansionBudget) { (frontier, _) =>
          Right(frontier.flatMap { r =>
            edgesOf(r, window).map { e =>
              PathSearch
                .Step(r, if e.researcherA == r then e.researcherB else e.researcherA, e.edgeId)
            }
          })
        }
        .map(_.map((researchers, edges) => GraphPathFact(researchers, edges, window, run)))
    }

object InMemoryGraph:
  /** Same construction bounds as the Neptune adapter. */
  def of(
      data: GraphData,
      graphLimit: Int,
      expansionBudget: Int,
      ticker: Ticker
  ): Either[PortError, InMemoryGraph] =
    if graphLimit < 1 || graphLimit > NeptuneGraphStore.MaxGraphLimit then
      Left(
        PortError.Rejected(
          "LIMIT_OUT_OF_RANGE",
          s"graphLimit must be within 1..${NeptuneGraphStore.MaxGraphLimit}"
        )
      )
    else
      GraphStore
        .requireExpansionBudget(expansionBudget)
        .map(budget => new InMemoryGraph(data, graphLimit, budget, ticker))
