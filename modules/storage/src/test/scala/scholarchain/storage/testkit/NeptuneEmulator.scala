package scholarchain.storage.testkit

import java.net.URI
import java.nio.charset.StandardCharsets.UTF_8

import scala.collection.mutable

import scholarchain.core.aws.{HttpOutcome, HttpRequest}
import scholarchain.core.id.CodePointOrder
import scholarchain.storage.graph.GraphData
import scholarchain.storage.neptune.{EdgeRow, NeptuneGraphModel, PropValue, VertexRow}
import scholarchain.storage.neptune.CypherTemplates as T
import scholarchain.storage.neptune.NeptuneGraphModel as M

/** In-process emulator of Neptune openCypher over HTTPS for the FIXED read templates (it is not a
  * Cypher engine), no socket. It holds a PROPERTY GRAPH (vertices and edges with scalar properties)
  * seeded only through `NeptuneGraphModel` row builders, i.e. the same rows step S2 will write as
  * bulk-loader CSV, and evaluates each template over those properties.
  *
  * DOCUMENTED behaviour it enforces (fact sheet of 2026-11-28, section 2):
  *   - `POST /openCypher` with the form fields `query` and `parameters` (a JSON object);
  *   - SigV4 for service `neptune-db` when IAM authentication is on (an unsigned request is 403);
  *   - LIMIT must be a static integer literal: a query whose LIMIT is a parameter is refused;
  *   - `id()` is the element's string `~id`.
  * ASSUMPTIONS (not on the fact sheet): the reply shape `{"results": [...]}`, the error body
  * `{"code", "detailedMessage", "requestId"}`, `MalformedQueryException` for an unknown query, and
  * string ordering by code point.
  *
  * A query text that is not exactly `<known template text> LIMIT <integer>` is a 400, so the
  * adapter can only ever send the fixed templates. Rows are returned in REVERSED order after the
  * ORDER BY / LIMIT cut, so the adapter's own re-sort is exercised.
  */
final class NeptuneEmulator(signed: Boolean = true) extends Emulator:
  val service = "neptune-db"
  val endpoint: URI = URI("https://neptune.emulator.test:8182")
  override def requireSigned: Boolean = signed

  private val vertices = mutable.Map.empty[String, VertexRow]
  private val edges = mutable.Map.empty[String, EdgeRow]

  /** (query text, parameters) of every handled request. */
  val queries: mutable.Buffer[(String, ujson.Value)] = mutable.ArrayBuffer.empty

  def addVertex(v: VertexRow): Unit = synchronized {
    TestKit.right(NeptuneGraphModel.check(v))
    vertices(v.id) = v
  }

  def addEdge(e: EdgeRow): Unit = synchronized {
    TestKit.right(NeptuneGraphModel.check(e))
    // the bulk loader refuses an edge whose endpoint vertex is missing
    require(
      vertices.contains(e.from) && vertices.contains(e.to),
      s"edge ${e.label} has a missing endpoint"
    )
    edges(e.id) = e
  }

  /** Replaces one property of a stored vertex without any check (malformed-data tests). */
  def corruptVertex(id: String, property: String, value: PropValue): Unit = synchronized {
    val v = vertices(id)
    vertices(id) = v.copy(props = v.props + (property -> value))
  }

  def vertexCount: Int = synchronized(vertices.size)
  def labelCount(label: String): Int = synchronized(vertices.values.count(_.label == label))

  /** Replaces one property of a stored edge without any check (malformed-data tests). */
  def corruptEdge(id: String, property: String, value: PropValue): Unit = synchronized {
    val e = edges(id)
    edges(id) = e.copy(props = e.props + (property -> value))
  }
  def edgeCount: Int = synchronized(edges.size)

  /** Seeds the whole graph of `data` through the model's row builders. */
  def seed(data: GraphData): Unit =
    import TestKit.right
    addVertex(M.graphRun(data.info))
    data.researchers.foreach(r => addVertex(right(M.researcher(r))))
    data.venues.foreach(v => addVertex(right(M.venue(v))))
    data.institutions.foreach(i => addVertex(right(M.institution(i))))
    data.topics.foreach(t => addVertex(right(M.topic(t))))
    data.works.foreach(w => addVertex(right(M.work(w))))
    data.works.flatMap(M.publishedIn).foreach(addEdge)
    data.authorMentions.foreach(m => addVertex(right(M.authorMention(m))))
    data.authored.foreach(e => addEdge(right(M.authored(e))))
    data.coauthored.foreach(e => addEdge(right(M.coauthoredWith(e))))
    data.support.foreach { s =>
      val (vertex, edge) = right(M.coauthorSupport(s))
      addVertex(vertex)
      addEdge(edge)
    }
    data.relations.foreach(e => addEdge(right(M.relationEdge(e))))
    data.evidence.foreach(v => addVertex(right(M.edgeEvidence(v))))

  private def err(status: Int, code: String): HttpOutcome =
    // the detailed message deliberately echoes a marker: never copied into an error
    TestKit.json(
      status,
      ujson.Obj(
        "code" -> code,
        "detailedMessage" -> s"emulator-message ${TestKit.SentinelToken}",
        "requestId" -> "emulator-request"
      )
    )

  protected def unsigned: HttpOutcome = err(403, "AccessDeniedException")

  private val Limited = "^(.*) LIMIT ([0-9]+)$".r

  protected def handle(req: HttpRequest): HttpOutcome =
    if req.method != "POST" || req.uri.getPath != "/openCypher" ||
      !req.header("content-type").contains("application/x-www-form-urlencoded")
    then err(400, "BadRequestException")
    else
      val form = TestKit.form(new String(req.body, UTF_8))
      val parameters = ujson.read(form.getOrElse("parameters", "{}"))
      val text = form.getOrElse("query", "")
      queries += (text -> parameters)
      text match
        case Limited(base, n) =>
          evaluate(base, parameters).map(_.take(n.toInt)) match
            case Some(rows) =>
              TestKit.json(200, ujson.Obj("results" -> ujson.Arr.from(rows.reverse)))
            case None => err(400, "MalformedQueryException")
        case _ => err(400, "MalformedQueryException")

  private def text(props: Map[String, PropValue], name: String): Option[String] =
    props.get(name).collect { case PropValue.Str(s) => s }

  private def whole(props: Map[String, PropValue], name: String): Long =
    props.get(name).collect { case PropValue.Whole(n) => n }.getOrElse(0L)

  private def run(props: Map[String, PropValue]): ujson.Value =
    text(props, "sourceExportRunId").fold[ujson.Value](ujson.Null)(ujson.Str(_))

  private def record(props: Map[String, PropValue]): ujson.Obj =
    ujson.Obj(
      "record" -> text(props, "record").fold[ujson.Value](ujson.Null)(ujson.Str(_)),
      "sourceExportRunId" -> run(props)
    )

  private def ordered[A](xs: Vector[A])(key: A => String): Vector[A] =
    xs.sortBy(key)(using CodePointOrder.ordering)

  private def labelled(label: String): Vector[VertexRow] =
    vertices.values.toVector.filter(_.label == label)
  private def edgesOf(label: String): Vector[EdgeRow] =
    edges.values.toVector.filter(_.label == label)
  private def isA(id: String, label: String): Boolean = vertices.get(id).exists(_.label == label)

  private def evaluate(base: String, p: ujson.Value): Option[Vector[ujson.Obj]] =
    def s(name: String): String = p(name).str
    def ids(name: String): Vector[String] = p(name).arr.toVector.map(_.str)
    def byIds(label: String) =
      labelled(label).filter(v => ids("ids").contains(v.id)).map(v => record(v.props))
    def edgeRecords(found: Vector[EdgeRow]) =
      ordered(found)(e => text(e.props, "edgeId").get).map(e => record(e.props))
    val handlers: Map[String, () => Vector[ujson.Obj]] = Map(
      T.GraphRun.text -> (() => labelled("GraphRun").map(v => record(v.props))),
      T.Researchers.text -> (() => byIds("Researcher")),
      T.Works.text -> (() => byIds("Work")),
      T.AuthorMentions.text -> (() => byIds("AuthorMention")),
      T.Venues.text -> (() => byIds("Venue")),
      T.Institutions.text -> (() => byIds("Institution")),
      T.Topics.text -> (() => byIds("Topic")),
      T.ResearchersByName.text -> (() =>
        ordered(
          labelled("Researcher").filter(v => text(v.props, "normalizedName").contains(s("name")))
        )(v => text(v.props, "researcherId").get).map(v => record(v.props))
      ),
      T.AuthoredBy.text -> (() =>
        edgeRecords(edgesOf("AUTHORED").filter(e => e.from == s("from") && isA(e.to, "Work")))
      ),
      T.AuthorsOf.text -> (() =>
        edgeRecords(edgesOf("AUTHORED").filter(e => e.to == s("work") && isA(e.to, "Work")))
      ),
      T.CoauthorEdges.text -> (() =>
        edgesOf("COAUTHORED_WITH")
          .filter(e =>
            (e.from == s("id") || e.to == s("id")) && text(e.props, "windowKey")
              .contains(s("window"))
          )
          .sortWith { (a, b) =>
            val (ca, cb) =
              (whole(a.props, "jointPublicationCount"), whole(b.props, "jointPublicationCount"))
            if ca != cb then ca > cb
            else
              CodePointOrder.compare(text(a.props, "edgeId").get, text(b.props, "edgeId").get) < 0
          }
          .map(e => record(e.props))
      ),
      T.CoauthorEdge.text -> (() =>
        edgeRecords(edgesOf("COAUTHORED_WITH").filter { e =>
          Set(e.from, e.to) == Set(s("a"), s("b")) && text(e.props, "windowKey")
            .contains(s("window"))
        })
      ),
      T.EdgeSupport.text -> (() =>
        ordered(
          labelled("CoauthorSupport").filter(v => text(v.props, "edgeId").contains(s("edgeId")))
        )(v => text(v.props, "workId").get).map(v => record(v.props))
      ),
      T.AffiliatedWith.text -> (() =>
        edgeRecords(edgesOf("AFFILIATED_WITH").filter(_.from == s("from")))
      ),
      T.HasTopic.text -> (() => edgeRecords(edgesOf("HAS_TOPIC").filter(_.from == s("from")))),
      T.EdgeEvidence.text -> (() =>
        ordered(
          labelled("EdgeEvidence").filter(v => text(v.props, "edgeId").contains(s("edgeId")))
        )(v => text(v.props, "evidenceId").get).map(v => record(v.props))
      ),
      T.WorksPublishedIn.text -> (() =>
        ordered(
          edgesOf("PUBLISHED_IN")
            .filter(e => e.to == s("venue") && isA(e.to, "Venue"))
            .map(e => vertices(e.from))
        )(v => text(v.props, "workId").get).map(v => record(v.props))
      ),
      T.PathFrontier.text -> (() =>
        val frontier = ids("frontier")
        val rows = edgesOf("COAUTHORED_WITH")
          .filter(e => text(e.props, "windowKey").contains(s("window")))
          .flatMap { e =>
            val edgeId = text(e.props, "edgeId").get
            Vector((e.from, e.to, edgeId, run(e.props)), (e.to, e.from, edgeId, run(e.props)))
              .filter(t => frontier.contains(t._1))
          }
          .sortWith { (a, b) =>
            val byEdge = CodePointOrder.compare(a._3, b._3)
            if byEdge != 0 then byEdge < 0 else CodePointOrder.compare(a._1, b._1) < 0
          }
        rows.map((from, to, edgeId, exportRun) =>
          ujson.Obj(
            "fromId" -> from,
            "toId" -> to,
            "edgeId" -> edgeId,
            "sourceExportRunId" -> exportRun
          )
        )
      )
    )
    handlers.get(base).flatMap { h =>
      // a missing or mistyped parameter is a malformed request
      scala.util.Try(h()).toOption
    }
