package scholarchain.storage.neptune

import java.net.{URI, URLEncoder}
import java.nio.charset.StandardCharsets.UTF_8

import scholarchain.core.aws.{AwsErrors, HttpRequest}
import scholarchain.core.port.PortError
import scholarchain.storage.aws.{AwsHttp, JsonBodies, ProviderErrors, Retry}

/** One fixed, versioned, READ-ONLY openCypher query: its template ID (`Retrieved.templateId`), its
  * text WITHOUT a LIMIT clause and the names of the parameters it uses. Instances exist only in
  * [[CypherTemplates]] (the constructor is private to this package), and every one is checked by
  * [[CypherTemplates.checkReadOnly]] when that object is initialised.
  */
final class CypherTemplate private[neptune] (
    val id: String,
    val text: String,
    val parameters: Vector[String]
):
  override def toString: String = s"CypherTemplate($id)"

/** A parameter value. Caller values reach Neptune ONLY as these, inside the JSON `parameters` form
  * field; no value is ever spliced into query text.
  */
enum CypherParam:
  case Text(value: String)
  case Texts(values: Vector[String])

/** The static LIMIT literals. Neptune openCypher does not support a non-static LIMIT or SKIP
  * (FACT-SHEET section 2), so a limit can never be a parameter: the adapter appends ONE OF THESE
  * literals to the template text and cuts the rows to the caller's bound itself.
  */
object CypherLimits:
  val Allowed: Vector[Int] = Vector(2, 11, 51, 101, 501, 1001, 5001, 20001)

  /** The smallest allowed literal that is >= `n`, None when `n` exceeds the largest. */
  def atLeast(n: Int): Option[Int] = Allowed.find(_ >= n)

/** The fixed query templates of the graph read side, over the shape of [[NeptuneGraphModel]].
  *
  * Every template: starts with `MATCH`; contains no write clause; names labels and property keys
  * literally (they cannot be parameters); takes every caller value as a `$parameter`; and, where
  * the result is ordered and cut, orders by the same keys the adapter re-sorts by. ASSUMPTION (not
  * on the fact sheet): Neptune orders ASCII strings like the code-point order the adapter uses (the
  * ordered keys are ASCII identifiers); the adapter re-sorts every result itself.
  *
  * openCypher templates UNVERIFIED against Neptune. NO CYPHER ENGINE HAS EVER EVALUATED THESE
  * TEXTS. The only thing that answers them is the test emulator, which dispatches on the template
  * text and computes the answer in Scala; that proves the request shape and the adapter's handling
  * of rows, and NOTHING about what Neptune returns for the query. A template that silently returned
  * fewer rows than intended would not be noticed locally. The first deployment must run the smoke
  * check of `live.NeptuneLiveIT` (all templates against a loaded sample, compared with expected
  * rows) before the read side is relied on.
  *
  * Every template that returns an element also returns the element's scalar `sourceExportRunId`
  * property; the adapter refuses a row whose value is not the served graph's export run
  * ([[NeptuneGraphStore]]). The template IDs stay `.v1`: the rows handed to callers are unchanged.
  */
object CypherTemplates:
  private def t(id: String, text: String, parameters: String*): CypherTemplate =
    CypherTemplate(id, text, parameters.toVector)

  private def byIds(id: String, label: String): CypherTemplate =
    t(
      id,
      s"MATCH (n:$label) WHERE id(n) IN $$ids RETURN n.record AS record, n.sourceExportRunId AS sourceExportRunId",
      "ids"
    )

  val GraphRun: CypherTemplate = t(
    "graph.run.v1",
    "MATCH (g:GraphRun) RETURN g.record AS record, g.sourceExportRunId AS sourceExportRunId"
  )

  val Researchers: CypherTemplate = byIds("graph.researchers.v1", "Researcher")
  val Works: CypherTemplate = byIds("graph.works.v1", "Work")
  val AuthorMentions: CypherTemplate = byIds("graph.author-mentions.v1", "AuthorMention")
  val Venues: CypherTemplate = byIds("graph.venues.v1", "Venue")
  val Institutions: CypherTemplate = byIds("graph.institutions.v1", "Institution")
  val Topics: CypherTemplate = byIds("graph.topics.v1", "Topic")

  val ResearchersByName: CypherTemplate = t(
    "graph.researchers-by-name.v1",
    "MATCH (n:Researcher) WHERE n.normalizedName = $name " +
      "RETURN n.record AS record, n.sourceExportRunId AS sourceExportRunId ORDER BY n.researcherId",
    "name"
  )

  val AuthoredBy: CypherTemplate = t(
    "graph.authored-by.v1",
    "MATCH (a)-[e:AUTHORED]->(:Work) WHERE id(a) = $from " +
      "RETURN e.record AS record, e.sourceExportRunId AS sourceExportRunId ORDER BY e.edgeId",
    "from"
  )

  val AuthorsOf: CypherTemplate = t(
    "graph.authors-of.v1",
    "MATCH ()-[e:AUTHORED]->(w:Work) WHERE id(w) = $work " +
      "RETURN e.record AS record, e.sourceExportRunId AS sourceExportRunId ORDER BY e.edgeId",
    "work"
  )

  val CoauthorEdges: CypherTemplate = t(
    "graph.coauthor-edges.v1",
    "MATCH (r:Researcher)-[e:COAUTHORED_WITH]-(:Researcher) " +
      "WHERE id(r) = $id AND e.windowKey = $window " +
      "RETURN e.record AS record, e.sourceExportRunId AS sourceExportRunId ORDER BY e.jointPublicationCount DESC, e.edgeId",
    "id",
    "window"
  )

  val CoauthorEdge: CypherTemplate = t(
    "graph.coauthor-edge.v1",
    "MATCH (a:Researcher)-[e:COAUTHORED_WITH]-(b:Researcher) " +
      "WHERE id(a) = $a AND id(b) = $b AND e.windowKey = $window " +
      "RETURN e.record AS record, e.sourceExportRunId AS sourceExportRunId ORDER BY e.edgeId",
    "a",
    "b",
    "window"
  )

  val EdgeSupport: CypherTemplate = t(
    "graph.edge-support.v1",
    "MATCH (s:CoauthorSupport) WHERE s.edgeId = $edgeId " +
      "RETURN s.record AS record, s.sourceExportRunId AS sourceExportRunId ORDER BY s.workId",
    "edgeId"
  )

  val AffiliatedWith: CypherTemplate = t(
    "graph.relations.affiliated-with.v1",
    "MATCH (a)-[e:AFFILIATED_WITH]->() WHERE id(a) = $from " +
      "RETURN e.record AS record, e.sourceExportRunId AS sourceExportRunId ORDER BY e.edgeId",
    "from"
  )

  val HasTopic: CypherTemplate = t(
    "graph.relations.has-topic.v1",
    "MATCH (a)-[e:HAS_TOPIC]->() WHERE id(a) = $from " +
      "RETURN e.record AS record, e.sourceExportRunId AS sourceExportRunId ORDER BY e.edgeId",
    "from"
  )

  val EdgeEvidence: CypherTemplate = t(
    "graph.edge-evidence.v1",
    "MATCH (s:EdgeEvidence) WHERE s.edgeId = $edgeId " +
      "RETURN s.record AS record, s.sourceExportRunId AS sourceExportRunId ORDER BY s.evidenceId",
    "edgeId"
  )

  val WorksPublishedIn: CypherTemplate = t(
    "graph.works-published-in.v1",
    "MATCH (w:Work)-[:PUBLISHED_IN]->(v:Venue) WHERE id(v) = $venue " +
      "RETURN w.record AS record, w.sourceExportRunId AS sourceExportRunId ORDER BY w.workId",
    "venue"
  )

  /** One level of the bounded breadth-first path expansion: the per-window COAUTHORED_WITH edges of
    * a frontier of researchers.
    */
  val PathFrontier: CypherTemplate = t(
    "graph.path-frontier.v1",
    "MATCH (r:Researcher)-[e:COAUTHORED_WITH]-(n:Researcher) " +
      "WHERE id(r) IN $frontier AND e.windowKey = $window " +
      "RETURN id(r) AS fromId, id(n) AS toId, e.edgeId AS edgeId, " +
      "e.sourceExportRunId AS sourceExportRunId ORDER BY e.edgeId, fromId",
    "frontier",
    "window"
  )

  val All: Vector[CypherTemplate] = Vector(
    GraphRun,
    Researchers,
    Works,
    AuthorMentions,
    Venues,
    Institutions,
    Topics,
    ResearchersByName,
    AuthoredBy,
    AuthorsOf,
    CoauthorEdges,
    CoauthorEdge,
    EdgeSupport,
    AffiliatedWith,
    HasTopic,
    EdgeEvidence,
    WorksPublishedIn,
    PathFrontier
  )

  /** Clause words that may not occur in a read template (matched as whole words, any case). */
  val ForbiddenWords: Set[String] = Set(
    "CREATE",
    "MERGE",
    "SET",
    "DELETE",
    "DETACH",
    "REMOVE",
    "DROP",
    "CALL",
    "LOAD",
    "FOREACH",
    "UNWIND",
    "LIMIT",
    "SKIP",
    "SHORTESTPATH",
    "ALLSHORTESTPATHS"
  )

  private val Parameter = "\\$([A-Za-z][A-Za-z0-9]*)".r

  /** Why `template` is not an acceptable read template, or None: it must start with `MATCH`, hold
    * no forbidden clause word (no write, no own LIMIT / SKIP, no shortest-path function), no `;`,
    * no quote character (so no literal value can be embedded) and use exactly its declared
    * parameters.
    */
  def checkReadOnly(template: CypherTemplate): Option[String] =
    val words = template.text.split("[^A-Za-z]+").toVector.map(_.toUpperCase(java.util.Locale.ROOT))
    val used = Parameter.findAllMatchIn(template.text).map(_.group(1)).toSet
    if !template.text.startsWith("MATCH ") then Some("a read template starts with MATCH")
    else if words.exists(ForbiddenWords) then Some("a read template has a forbidden clause word")
    else if template.text.exists(c => c == ';' || c == '\'' || c == '"' || c == '`') then
      Some("a read template has a quote or a statement separator")
    else if used != template.parameters.toSet then
      Some("a read template does not use exactly its declared parameters")
    else None

  All.foreach(x => require(checkReadOnly(x).isEmpty, s"template ${x.id} is not read-only"))
  require(All.map(_.id).distinct.size == All.size, "template ids must be distinct")

  /** The query text sent for a template and one of the static limits; Left for any other limit. */
  def render(template: CypherTemplate, limit: Int): Either[String, String] =
    if CypherLimits.Allowed.contains(limit) then Right(s"${template.text} LIMIT $limit")
    else Left("the LIMIT literal is not one of the static limits")

  /** Every query text the adapter can ever send (templates x static limits). */
  def allTexts: Set[String] =
    (for x <- All; l <- CypherLimits.Allowed yield s"${x.text} LIMIT $l").toSet

/** The READ path of Neptune openCypher over HTTPS (FACT-SHEET section 2): `POST
  * https://<endpoint>:<port>/openCypher` with the form fields `query` and `parameters` (a JSON
  * object), `application/x-www-form-urlencoded`, signed with SigV4 for service `neptune-db` when
  * IAM database authentication is on.
  *
  *   - It can only run a [[CypherTemplate]] with one of the static [[CypherLimits]]; it has no
  *     method that takes query text, and no mutation method. It is built with its OWN [[AwsHttp]]
  *     (its own credentials provider), so a role holding only `neptune-db:ReadDataViaQuery` can be
  *     supplied; a loader's write path (step S2) is a separate object with separate credentials.
  *   - Reads are retried on throttling and 5xx (bounded). NOT retried: a timeout of any kind (the
  *     client-side request timeout, HTTP 408, and the server-side `TimeLimitExceededException`, all
  *     `Timeout`) and `MemoryLimitExceededException` (`Rejected`), because the same query would run
  *     into the same limit again and only add load. UNVERIFIED: those two error codes and the error
  *     body shape `{"code": ...}` (not on the fact sheet); an unknown shape falls back to the HTTP
  *     status.
  *   - The reply is `{"results": [ {column: value, ...}, ... ]}`; more rows than the LIMIT sent is
  *     `Malformed`.
  */
final class OpenCypherClient(http: AwsHttp, endpoint: URI, retry: Retry):
  import OpenCypherClient.*

  private val dep = "neptune"
  val uri: URI = URI(s"${endpoint.toString.stripSuffix("/")}/openCypher")

  def run(
      template: CypherTemplate,
      limit: Int,
      parameters: Map[String, CypherParam]
  ): Either[PortError, Vector[ujson.Obj]] =
    for
      _ <- Either.cond(
        parameters.keySet == template.parameters.toSet,
        (),
        PortError.Rejected("INVALID_QUERY_PARAMETERS", s"parameters of ${template.id} do not match")
      )
      query <- CypherTemplates
        .render(template, limit)
        .left
        .map(e => PortError.Rejected("INVALID_QUERY_LIMIT", e))
      rows <- send(request(uri, query, parameters), limit)
    yield rows

  private def send(req: HttpRequest, limit: Int): Either[PortError, Vector[ujson.Obj]] =
    // Right(Left(e)) is a final error: it leaves the retry loop at once.
    val outcome: Either[PortError, Either[PortError, Vector[ujson.Obj]]] =
      // a CLIENT-side timeout is not retried either: the query that ran out of time once would be
      // sent again in full, up to four times the load on a cluster that is already slow
      retry.timed(e => e.retryable && !e.isInstanceOf[PortError.Timeout])(cap =>
        http.send(req, cap).flatMap { r =>
          if r.status == 200 then
            JsonBodies.parseObject(dep, r.body).flatMap(rows(_, limit)).map(Right(_))
          else
            AwsErrors.jsonErrorType(r) match
              case Some(TimeLimitExceeded)   => Right(Left(PortError.Timeout(dep)))
              case Some(MemoryLimitExceeded) =>
                Right(Left(PortError.Rejected(MemoryLimitExceeded, s"$dep query memory limit")))
              case _ => Left(ProviderErrors.jsonError(dep, r))
        }
      )
    outcome.flatten

  private def rows(o: ujson.Obj, limit: Int): Either[PortError, Vector[ujson.Obj]] =
    JsonBodies.array(o, "results") match
      case None     => Left(PortError.Malformed(s"$dep reply has no results array"))
      case Some(xs) =>
        val objs = xs.collect { case r: ujson.Obj => r }
        if objs.size != xs.size then Left(PortError.Malformed(s"$dep result row is not an object"))
        else if objs.size > limit then
          Left(PortError.Malformed(s"$dep returned more rows than the LIMIT"))
        else Right(objs)

object OpenCypherClient:
  val TimeLimitExceeded = "TimeLimitExceededException"
  val MemoryLimitExceeded = "MemoryLimitExceededException"
  val ContentType = "application/x-www-form-urlencoded"
  val SigningService = "neptune-db"

  def parametersJson(parameters: Map[String, CypherParam]): ujson.Obj =
    ujson.Obj.from(parameters.toVector.sortBy(_._1).map {
      case (k, CypherParam.Text(v))   => k -> ujson.Str(v)
      case (k, CypherParam.Texts(vs)) => k -> ujson.Arr.from(vs.map(ujson.Str(_)))
    })

  /** The form-encoded request: `query=<text>&parameters=<JSON object>`. */
  def request(uri: URI, query: String, parameters: Map[String, CypherParam]): HttpRequest =
    val body = "query=" + URLEncoder.encode(query, UTF_8) + "&parameters=" +
      URLEncoder.encode(ujson.write(parametersJson(parameters)), UTF_8)
    HttpRequest("POST", uri, Vector("content-type" -> ContentType), body.getBytes(UTF_8))

  /** `https://<host>:<port>` from the configured endpoint (a bare host or `https://<host>`). */
  def endpointFor(endpoint: String, port: Int): Either[String, URI] =
    val host = endpoint.stripPrefix("https://").stripSuffix("/")
    if host.isEmpty || !host.forall(c => (c < 128 && c.isLetterOrDigit) || c == '.' || c == '-')
    then Left("neptune.endpoint must be a host name (optionally https://<host>)")
    else if port < 1 || port > 65535 then Left("neptune.port must be within 1..65535")
    else Right(URI(s"https://$host:$port"))

  def string(row: ujson.Obj, column: String): Either[PortError, String] =
    row.value.get(column) match
      case Some(ujson.Str(s)) => Right(s)
      case _ => Left(PortError.Malformed(s"neptune column $column is not a string"))
