package scholarchain.storage.neptune

import scala.util.control.NonFatal

import scholarchain.core.enums.EdgeClass
import scholarchain.core.id.{AuthorMentionId, CoauthorEdgeId, CodePointOrder, GraphEdgeIdV2}
import scholarchain.core.id.{ResearcherId, StableRef, WorkId}
import scholarchain.core.json.{JsonGuard, RecordCodec, ScholarJson, Wire}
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
import scholarchain.storage.graph.PathSearch
import scholarchain.storage.neptune.CypherParam.{Text, Texts}
import scholarchain.storage.neptune.CypherTemplates as T

/** [[GraphStore]] over Neptune openCypher, for the property graph of [[NeptuneGraphModel]].
  *
  *   - Every method runs one of the fixed read templates of [[CypherTemplates]] with caller values
  *     as parameters and a static LIMIT literal ([[CypherLimits]]); a row is the decoded `record`
  *     property (the exported core row, unchanged). A row that does not decode, or that does not
  *     answer the question asked (another ID, another window, another endpoint), is `Malformed`.
  *   - Bounds are checked with the core helpers BEFORE any query; a violated bound is `Rejected`.
  *     For a caller limit `n` the adapter asks for the smallest static limit above `n`, re-sorts
  *     the rows in the port's order, returns `n` and sets `truncated` when more came back.
  *   - `edgeSupport` and `edgeEvidence` run one bounded query PER edge ID (at most 100), because a
  *     per-edge limit cannot be expressed with one static LIMIT.
  *   - `shortestPath` is the bounded breadth-first expansion of [[PathSearch]] over the
  *     `graph.path-frontier.v1` template, with the configured budget (at most the core maximum).
  *
  * THE SERVED GRAPH AND ITS ROWS (provenance, CLAUDE.md rule 4).
  *   - The served-graph pointer is the single `GraphRun` vertex. `producingRunId` of every result
  *     is its `graphRunId`.
  *   - EVERY ROW IS CROSS-CHECKED: each template returns the element's scalar `sourceExportRunId`
  *     property next to its payload, and a row whose value is not the pointer's `sourceExportRunId`
  *     is `Malformed` (never served under the pointer's run). So rows of another export, left in
  *     the cluster by a later or partial load, are refused the moment one is read, whatever the age
  *     of the cached pointer.
  *   - The pointer is CACHED FOR A BOUNDED AGE (`pointerMaxAgeMs` on the injected ticker; 0 =
  *     re-read on every call). Chosen over re-reading per call because a per-call re-read doubles
  *     the queries of every single-query read, while the row cross-check above already catches
  *     foreign rows at once; the age only bounds how long a CHANGED pointer (a different graph, or
  *     a second `GraphRun` vertex, which is `Malformed`) can go unnoticed by calls that return no
  *     row. `graphRun()` always re-reads and refreshes the cache.
  *
  * DEADLINE. A port call that makes several queries (`edgeSupport`, `edgeEvidence`, `shortestPath`)
  * checks one overall deadline (`callDeadlineMs` on the injected ticker) before each query and ends
  * as `Timeout("neptune")` when it is passed; a single query is bounded by the client's timeout.
  *
  * PATHS. The frontier template returns bare IDs, so before a path is returned EVERY edge of it is
  * read again through the checked edge read (`coauthorEdge`: decoded `record`, window, endpoints,
  * export run) and must carry the edge ID the expansion reported; otherwise the result is
  * `Malformed`. That is at most `maxHops` extra queries. COST NOTE: one frontier query asks for the
  * per-window edges of up to 100 researchers with `ORDER BY e.edgeId, fromId` and a LIMIT of
  * `remaining budget + 1`; around a hub this makes the engine sort up to that many rows per level.
  * The expansion budget bounds the total, not the cost of one level.
  */
final class NeptuneGraphStore private (
    client: OpenCypherClient,
    graphLimit: Int,
    expansionBudget: Int,
    ticker: Ticker,
    pointerMaxAgeMs: Long,
    callDeadlineMs: Long
) extends GraphStore:
  import NeptuneGraphStore.*

  /** The pointer and the ticker reading at which it was read. */
  @volatile private var served: Option[(GraphRunInfo, Long)] = None

  def graphRun(): Either[PortError, GraphRunInfo] =
    client.run(T.GraphRun, 2, Map.empty).flatMap { rows =>
      if rows.isEmpty then Left(PortError.NotFound("no served graph run"))
      else if rows.size > 1 then Left(PortError.Malformed("more than one GraphRun vertex"))
      else
        for
          info <- OpenCypherClient.string(rows.head, RecordColumn).flatMap(readInfo)
          _ <- sameRun(rows.head, info)
        yield
          served = Some((info, ticker.nanos()))
          info
    }

  /** The served pointer: the cached one while it is younger than `pointerMaxAgeMs`. */
  private def pointer(): Either[PortError, GraphRunInfo] =
    served match
      case Some((info, at)) if Ticker.elapsedMs(at, ticker.nanos()) < pointerMaxAgeMs =>
        Right(info)
      case _ => graphRun()

  /** `Malformed` unless the row's `sourceExportRunId` column is the pointer's export run. */
  private def sameRun(row: ujson.Obj, info: GraphRunInfo): Either[PortError, Unit] =
    OpenCypherClient.string(row, RunColumn).flatMap { run =>
      if run == info.sourceExportRunId.value then Right(())
      else Left(PortError.Malformed("a graph row is of another export run than the served graph"))
    }

  private final class Deadline:
    private val started = ticker.nanos()
    def check(): Either[PortError, Unit] =
      if Ticker.elapsedMs(started, ticker.nanos()) > callDeadlineMs then
        Left(PortError.Timeout("neptune"))
      else Right(())

  private def records[R](
      rows: Vector[ujson.Obj],
      info: GraphRunInfo
  )(using RecordCodec[R]): Either[PortError, Vector[R]] =
    sequence(rows.map { row =>
      sameRun(row, info).flatMap { _ =>
        OpenCypherClient.string(row, RecordColumn).flatMap { line =>
          Wire.decode[R](line).left.map { fs =>
            val codes = fs.map(_.code.toString).distinct.sorted.take(4).mkString(",")
            PortError.Malformed(s"a graph record does not decode ($codes)")
          }
        }
      }
    })

  private def staticLimit(n: Int): Either[PortError, Int] =
    CypherLimits
      .atLeast(n)
      .toRight(PortError.Rejected("LIMIT_OUT_OF_RANGE", "no static limit fits"))

  /** A batch lookup by ID: rows in the order of `ids`, unknown IDs omitted. */
  private def byIds[I, R](template: CypherTemplate, ids: Vector[I], value: I => String)(
      idOf: R => String
  )(using RecordCodec[R]): Either[PortError, Retrieved[R]] =
    val started = ticker.nanos()
    for
      asked <- GraphStore.requireIds(ids)
      info <- pointer()
      producing = info.graphRunId
      wanted = asked.map(value)
      limit <- staticLimit(GraphStore.MaxBatchIds + 1)
      rows <- client.run(template, limit, Map("ids" -> Texts(wanted)))
      found <- records[R](rows, info)
      _ <- answers(found.forall(r => wanted.contains(idOf(r))) && distinct(found.map(idOf)))
    yield
      val position = wanted.zipWithIndex.toMap
      Retrieved(
        found.sortBy(r => position(idOf(r))),
        template.id,
        producing,
        truncated = false,
        Ticker.elapsedMs(started, ticker.nanos())
      )

  /** A bounded, ordered listing: `limit` rows of the port's order and the truncation flag. */
  private def listed[R](
      template: CypherTemplate,
      parameters: Map[String, CypherParam],
      limit: Int,
      ordering: Ordering[R]
  )(belongs: R => Boolean)(using RecordCodec[R]): Either[PortError, Retrieved[R]] =
    val started = ticker.nanos()
    for
      bound <- GraphStore.requireLimit(limit, graphLimit)
      info <- pointer()
      producing = info.graphRunId
      static <- staticLimit(bound + 1)
      rows <- client.run(template, static, parameters)
      found <- records[R](rows, info)
      _ <- answers(found.forall(belongs))
    yield Retrieved.bounded(
      found.sorted(using ordering),
      bound,
      template.id,
      producing,
      Ticker.elapsedMs(started, ticker.nanos())
    )

  def researchers(ids: Vector[ResearcherId]): Either[PortError, Retrieved[ResearcherNode]] =
    byIds[ResearcherId, ResearcherNode](T.Researchers, ids, _.value)(_.researcherId.value)

  def researchersByName(
      normalizedName: String,
      limit: Int
  ): Either[PortError, Retrieved[ResearcherNode]] =
    GraphStore.requireName(normalizedName).flatMap { name =>
      listed[ResearcherNode](
        T.ResearchersByName,
        Map("name" -> Text(name)),
        limit,
        by(_.researcherId.value)
      )(r => NeptuneGraphModel.normalizedResearcherName(r.displayName) == name)
    }

  def works(ids: Vector[WorkId]): Either[PortError, Retrieved[WorkNode]] =
    byIds[WorkId, WorkNode](T.Works, ids, _.value)(_.workId.value)

  def authorMentions(
      ids: Vector[AuthorMentionId]
  ): Either[PortError, Retrieved[AuthorMentionNode]] =
    byIds[AuthorMentionId, AuthorMentionNode](T.AuthorMentions, ids, _.value)(_.mentionId.value)

  def venues(ids: Vector[StableRef]): Either[PortError, Retrieved[Venue]] =
    byIds[StableRef, Venue](T.Venues, ids, _.value)(_.venueId.value)

  def institutions(ids: Vector[StableRef]): Either[PortError, Retrieved[Institution]] =
    byIds[StableRef, Institution](T.Institutions, ids, _.value)(_.institutionId.value)

  def topics(ids: Vector[StableRef]): Either[PortError, Retrieved[Topic]] =
    byIds[StableRef, Topic](T.Topics, ids, _.value)(_.topicId.value)

  def authoredBy(fromId: StableRef, limit: Int): Either[PortError, Retrieved[AuthoredEdge]] =
    listed[AuthoredEdge](
      T.AuthoredBy,
      Map("from" -> Text(fromId.value)),
      limit,
      by(_.edgeId.value)
    )(
      _.fromId == fromId
    )

  def authorsOf(workId: WorkId, limit: Int): Either[PortError, Retrieved[AuthoredEdge]] =
    listed[AuthoredEdge](T.AuthorsOf, Map("work" -> Text(workId.value)), limit, by(_.edgeId.value))(
      _.workId == workId
    )

  def coauthorEdges(
      id: ResearcherId,
      window: WindowKey,
      limit: Int
  ): Either[PortError, Retrieved[CoauthoredWithEdge]] =
    listed[CoauthoredWithEdge](
      T.CoauthorEdges,
      Map("id" -> Text(id.value), "window" -> Text(window.value)),
      limit,
      GraphStore.edgeOrdering
    )(e => e.windowKey == window && (e.researcherA == id || e.researcherB == id))

  def coauthorEdge(
      a: ResearcherId,
      b: ResearcherId,
      window: WindowKey
  ): Either[PortError, Option[CoauthoredWithEdge]] =
    if a == b then Right(None)
    else
      val parameters =
        Map("a" -> Text(a.value), "b" -> Text(b.value), "window" -> Text(window.value))
      for
        info <- pointer()
        rows <- client.run(T.CoauthorEdge, 2, parameters)
        found <- records[CoauthoredWithEdge](rows, info)
        _ <- answers(
          found.size <= 1 && found.forall { e =>
            e.windowKey == window && Set(e.researcherA, e.researcherB) == Set(a, b)
          }
        )
      yield found.headOption

  /** One bounded query per edge ID; rows grouped in the order of `edgeIds`. */
  private def perEdge[I, R](
      template: CypherTemplate,
      edgeIds: Vector[I],
      value: I => String,
      limitPerEdge: Int,
      ordering: Ordering[R]
  )(edgeOf: R => String)(using RecordCodec[R]): Either[PortError, Retrieved[R]] =
    val started = ticker.nanos()
    val deadline = Deadline()
    for
      asked <- GraphStore.requireIds(edgeIds)
      bound <- GraphStore.requireLimit(limitPerEdge, graphLimit)
      info <- pointer()
      producing = info.graphRunId
      static <- staticLimit(bound + 1)
      // one query per edge, stopped at the first failure (so nothing runs past the deadline)
      groups <- asked.foldLeft[Either[PortError, Vector[Vector[R]]]](Right(Vector.empty)) {
        (acc, id) =>
          for
            done <- acc
            _ <- deadline.check()
            rows <- client.run(template, static, Map("edgeId" -> Text(value(id))))
            found <- records[R](rows, info)
            _ <- answers(found.forall(r => edgeOf(r) == value(id)))
          yield done :+ found.sorted(using ordering)
      }
    yield Retrieved(
      groups.flatMap(_.take(bound)),
      template.id,
      producing,
      truncated = groups.exists(_.size > bound),
      Ticker.elapsedMs(started, ticker.nanos())
    )

  def edgeSupport(
      edgeIds: Vector[CoauthorEdgeId],
      limitPerEdge: Int
  ): Either[PortError, Retrieved[CoauthorEdgeSupport]] =
    perEdge[CoauthorEdgeId, CoauthorEdgeSupport](
      T.EdgeSupport,
      edgeIds,
      _.value,
      limitPerEdge,
      by(_.workId.value)
    )(_.edgeId.value)

  def relations(
      fromId: StableRef,
      edgeType: EdgeClass,
      limit: Int
  ): Either[PortError, Retrieved[GraphEdgeV2]] =
    GraphStore.requireRelationType(edgeType).flatMap { relation =>
      val template = if relation == EdgeClass.AFFILIATED_WITH then T.AffiliatedWith else T.HasTopic
      listed[GraphEdgeV2](template, Map("from" -> Text(fromId.value)), limit, by(_.edgeId.value))(
        e => e.fromId == fromId && e.edgeType == relation
      )
    }

  def edgeEvidence(
      edgeIds: Vector[GraphEdgeIdV2],
      limitPerEdge: Int
  ): Either[PortError, Retrieved[GraphEdgeEvidence]] =
    perEdge[GraphEdgeIdV2, GraphEdgeEvidence](
      T.EdgeEvidence,
      edgeIds,
      _.value,
      limitPerEdge,
      by(_.evidenceId.value)
    )(_.edgeId.value)

  def worksPublishedIn(venueId: StableRef, limit: Int): Either[PortError, Retrieved[WorkNode]] =
    listed[WorkNode](
      T.WorksPublishedIn,
      Map("venue" -> Text(venueId.value)),
      limit,
      by(_.workId.value)
    )(
      _.venueId.contains(venueId)
    )

  def shortestPath(
      from: ResearcherId,
      to: ResearcherId,
      maxHops: Int,
      window: WindowKey
  ): Either[PortError, Option[GraphPathFact]] =
    val deadline = Deadline()
    for
      hops <- GraphStore.requireHops(maxHops)
      info <- pointer()
      found <- PathSearch.shortest(from, to, hops, expansionBudget)(expand(window, info, deadline))
      _ <- found.fold[Either[PortError, Unit]](Right(()))((researchers, edges) =>
        verifyPath(researchers, edges, window, deadline)
      )
    yield found.map((researchers, edges) =>
      GraphPathFact(researchers, edges, window, info.graphRunId)
    )

  /** Every edge of a found path, read again through the checked edge read (see the class comment).
    */
  private def verifyPath(
      researchers: Vector[ResearcherId],
      edges: Vector[CoauthorEdgeId],
      window: WindowKey,
      deadline: Deadline
  ): Either[PortError, Unit] =
    researchers
      .zip(researchers.drop(1))
      .zip(edges)
      .foldLeft[Either[PortError, Unit]](Right(())) { case (acc, ((a, b), edgeId)) =>
        for
          _ <- acc
          _ <- deadline.check()
          served <- coauthorEdge(a, b, window)
          _ <-
            if served.exists(_.edgeId == edgeId) then Right(())
            else Left(PortError.Malformed("a path edge is not the served edge of its pair"))
        yield ()
      }

  private def expand(window: WindowKey, info: GraphRunInfo, deadline: Deadline)(
      frontier: Vector[ResearcherId],
      atLeast: Int
  ): Either[PortError, Vector[PathSearch.Step]] =
    for
      _ <- deadline.check()
      static <- staticLimit(atLeast)
      rows <- client.run(
        T.PathFrontier,
        static,
        Map("frontier" -> Texts(frontier.map(_.value)), "window" -> Text(window.value))
      )
      steps <- sequence(rows.map(row => sameRun(row, info).flatMap(_ => step(row))))
    yield steps

  private def step(row: ujson.Obj): Either[PortError, PathSearch.Step] =
    val parsed =
      for
        from <- OpenCypherClient
          .string(row, "fromId")
          .toOption
          .flatMap(ResearcherId.parse(_).toOption)
        to <- OpenCypherClient.string(row, "toId").toOption.flatMap(ResearcherId.parse(_).toOption)
        edge <- OpenCypherClient
          .string(row, "edgeId")
          .toOption
          .flatMap(CoauthorEdgeId.parse(_).toOption)
      yield PathSearch.Step(from, to, edge)
    parsed.toRight(PortError.Malformed("a path expansion row has malformed IDs"))

object NeptuneGraphStore:
  val RecordColumn = "record"
  val RunColumn: String = NeptuneGraphModel.SourceExportRunId

  /** Largest configured `retrieval.graphLimit` the adapter serves: a listing asks for `limit + 1`
    * rows and needs a static LIMIT literal above it.
    */
  val MaxGraphLimit = 5000

  /** Default age bound of the cached served-graph pointer and default overall deadline of a
    * multi-query port call (design choices of this adapter, not service limits).
    */
  val DefaultPointerMaxAgeMs = 30000L
  val DefaultCallDeadlineMs = 30000L

  /** Left when `graphLimit` is outside 1..[[MaxGraphLimit]], the expansion budget is outside the
    * core range (`GraphStore.requireExpansionBudget`), `pointerMaxAgeMs` is negative or
    * `callDeadlineMs` is not positive.
    */
  def of(
      client: OpenCypherClient,
      graphLimit: Int,
      expansionBudget: Int,
      ticker: Ticker,
      pointerMaxAgeMs: Long = DefaultPointerMaxAgeMs,
      callDeadlineMs: Long = DefaultCallDeadlineMs
  ): Either[PortError, NeptuneGraphStore] =
    if graphLimit < 1 || graphLimit > MaxGraphLimit then
      Left(PortError.Rejected("LIMIT_OUT_OF_RANGE", s"graphLimit must be within 1..$MaxGraphLimit"))
    else if pointerMaxAgeMs < 0 || callDeadlineMs < 1 then
      Left(
        PortError.Rejected(
          "LIMIT_OUT_OF_RANGE",
          "pointerMaxAgeMs must be >= 0 and callDeadlineMs >= 1"
        )
      )
    else
      GraphStore
        .requireExpansionBudget(expansionBudget)
        .map(budget =>
          new NeptuneGraphStore(client, graphLimit, budget, ticker, pointerMaxAgeMs, callDeadlineMs)
        )

  private def by[R](key: R => String): Ordering[R] =
    (a: R, b: R) => CodePointOrder.compare(key(a), key(b))

  private def distinct(ids: Vector[String]): Boolean = ids.distinct.size == ids.size

  private def answers(ok: Boolean): Either[PortError, Unit] =
    if ok then Right(()) else Left(PortError.Malformed("a graph row does not answer the query"))

  private def sequence[A](xs: Vector[Either[PortError, A]]): Either[PortError, Vector[A]] =
    xs.foldLeft[Either[PortError, Vector[A]]](Right(Vector.empty)) { (acc, x) =>
      acc.flatMap(v => x.map(v :+ _))
    }

  /** The `GraphRun` record: core JSON of [[GraphRunInfo]], which must pass its own validation. */
  def readInfo(json: String): Either[PortError, GraphRunInfo] =
    if !JsonGuard.depthWithin(json, 8) then
      Left(PortError.Malformed("the GraphRun record is nested"))
    else
      val read =
        try Right(ScholarJson.read[GraphRunInfo](json))
        catch case NonFatal(_) => Left(PortError.Malformed("the GraphRun record does not decode"))
      read.flatMap { info =>
        if GraphRunInfo.validate(info).isEmpty then Right(info)
        else Left(PortError.Malformed("the GraphRun record is invalid"))
      }
