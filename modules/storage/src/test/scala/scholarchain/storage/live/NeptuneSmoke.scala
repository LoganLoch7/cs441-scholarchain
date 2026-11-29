package scholarchain.storage.live

import java.nio.charset.StandardCharsets.UTF_8

import munit.Assertions.*

import scholarchain.core.enums.{DataScope, EdgeClass}
import scholarchain.core.port.GraphStore
import scholarchain.storage.load.{
  EmitGroup,
  GraphEmit,
  GraphParams,
  GraphValidation,
  GraphValidator
}
import scholarchain.storage.neptune.{
  CypherTemplates,
  EdgeRow,
  GremlinCsv,
  NeptuneGraphModel as M,
  PropDef,
  PropValue,
  VertexRow
}
import scholarchain.storage.testkit.{CsvReader, FixtureData, LoadFixture, MemoryRows, Samples}
import scholarchain.storage.testkit.TestKit.right

/** The first-deployment SMOKE CHECK of the graph read side, as data and assertions that do not
  * depend on where the graph is served from: the fixture graph, its two bulk-load files (ONE for
  * all vertices, ONE for all edges) and the expected answer of every read template.
  *
  * It is used twice: by `NeptuneSmokeOfflineSuite` against the in-process emulator (which proves
  * that the expectations are right for the adapter, and nothing about Neptune), and by the gated
  * `NeptuneLiveIT` against a real cluster (never run so far). openCypher templates UNVERIFIED
  * against Neptune until the latter has passed.
  */
object NeptuneSmoke:
  /** A vertex String with a backslash, `;`, a quote, a comma and non-ASCII text. */
  val HostileTitle = "back\\slash; semi;colon, \"quoted\", café"

  /** A `;` inside an EDGE's `record` (the J5 export has such values on AFFILIATED_WITH). */
  val HostileEdgeLabel = "synthetic employment; not an affiliation at publication time"

  /** The synthetic fixture graph with the hostile values. */
  val data: FixtureData =
    val base = LoadFixture.data
    base.copy(
      works = base.works.head.copy(title = HostileTitle) +: base.works.tail,
      affiliated =
        base.affiliated.map(e => e.copy(properties = e.properties + ("label" -> HostileEdgeLabel)))
    )

  lazy val validation: GraphValidation = right(
    GraphValidator.validate(
      MemoryRows(data),
      GraphParams(
        M.graphContentRunId(Samples.exportRun, "f" * 64),
        Samples.exportRun,
        scratchCandidate = true,
        DataScope.SYNTHETIC_FIXTURE
      )
    )
  )

  private def rowsOf(group: EmitGroup): String =
    GremlinCsv.headerLine(group.header) +
      right(GraphEmit.lines(group, MemoryRows(data), validation))._1
        .map(l => new String(l._2, UTF_8))
        .mkString

  private def group(kind: String, label: String): EmitGroup =
    GraphEmit.Groups.find(g => g.kind == kind && g.label == label).get

  lazy val vertices: Vector[VertexRow] =
    M.Vertices.flatMap(d => CsvReader.vertices(d, rowsOf(group(GraphEmit.VertexKind, d.label))))

  lazy val edges: Vector[EdgeRow] =
    M.Edges.flatMap(d => CsvReader.edges(d, rowsOf(group(GraphEmit.EdgeKind, d.label))))

  /** The union of the columns of several labels: one column per property name. A property name with
    * two different types across labels cannot share a column and fails the build.
    */
  def union(defs: Vector[Vector[PropDef]]): Vector[PropDef] =
    val all = defs.flatten
    val byName = all.groupBy(_.name)
    byName.foreach((name, ps) => require(ps.map(_.tpe).distinct.size == 1, s"$name: two types"))
    all.map(_.name).distinct.map(n => byName(n).head)

  val vertexColumns: Vector[PropDef] = union(M.Vertices.map(_.props))
  val edgeColumns: Vector[PropDef] = union(M.Edges.map(_.props))

  private def cell(props: Map[String, PropValue], p: PropDef): String =
    props.get(p.name).fold("")(GremlinCsv.value)

  /** ONE Gremlin CSV file for all vertex labels (an empty field = the property is not created). */
  lazy val vertexFile: String =
    GremlinCsv.line(
      Vector("~id", "~label") ++ vertexColumns.map(p => s"${p.name}:${p.tpe.csvType}(single)")
    ) + vertices
      .map(v => GremlinCsv.line(Vector(v.id, v.label) ++ vertexColumns.map(cell(v.props, _))))
      .mkString

  /** ONE Gremlin CSV file for all edge labels (scalar columns only). */
  lazy val edgeFile: String =
    GremlinCsv.line(
      Vector("~id", "~from", "~to", "~label") ++
        edgeColumns.map(p => s"${p.name}:${p.tpe.csvType}")
    ) + edges
      .map(e =>
        GremlinCsv.line(Vector(e.id, e.from, e.to, e.label) ++ edgeColumns.map(cell(e.props, _)))
      )
      .mkString

  /** ALL 18 read templates through the graph port, each compared with the fixture's rows. */
  def check(graph: GraphStore): Unit =
    assertEquals(CypherTemplates.All.size, 18)
    val r = Samples.researcherIds
    val researcherRef = Samples.ref(r(0).value)
    // graph.run.v1
    assertEquals(right(graph.graphRun()), validation.info)
    // graph.researchers / works / author-mentions / venues / institutions / topics .v1
    assertEquals(right(graph.researchers(r)).items, data.researchers)
    assertEquals(right(graph.works(Samples.workIds)).items, data.works)
    assertEquals(
      right(graph.works(Vector(data.works.head.workId))).items.map(_.title),
      Vector(HostileTitle),
      "a backslash and ';' in a vertex String survive the load"
    )
    assertEquals(right(graph.authorMentions(data.mentions.map(_.mentionId))).items, data.mentions)
    assertEquals(right(graph.venues(data.venues.map(_.venueId))).items, data.venues)
    assertEquals(
      right(graph.institutions(data.institutions.map(_.institutionId))).items,
      data.institutions
    )
    assertEquals(right(graph.topics(data.topics.map(_.topicId))).items, data.topics)
    // graph.researchers-by-name.v1
    assertEquals(
      right(graph.researchersByName(M.normalizedResearcherName("Ada Example"), 5)).items.toSet,
      data.researchers.take(2).toSet
    )
    // graph.authored-by.v1 / graph.authors-of.v1
    assertEquals(
      right(graph.authoredBy(researcherRef, 20)).items.toSet,
      data.authored.filter(_.fromId == researcherRef).toSet
    )
    val work = data.works.head.workId
    assertEquals(
      right(graph.authorsOf(work, 20)).items.toSet,
      data.authored.filter(_.workId == work).toSet
    )
    // graph.coauthor-edges.v1 / graph.coauthor-edge.v1 / graph.edge-support.v1
    val ofOne = data.coauthored.filter(e =>
      e.windowKey == Samples.early && (e.researcherA == r(1) || e.researcherB == r(1))
    )
    assertEquals(right(graph.coauthorEdges(r(1), Samples.early, 10)).items.toSet, ofOne.toSet)
    val edge = LoadFixture.edges.head
    assertEquals(
      right(graph.coauthorEdge(edge.researcherA, edge.researcherB, Samples.early)),
      Some(edge)
    )
    assertEquals(
      right(graph.coauthorEdge(edge.researcherA, edge.researcherB, Samples.late)),
      Some(LoadFixture.edges(2)),
      "one edge per window"
    )
    assertEquals(
      right(graph.edgeSupport(Vector(edge.edgeId), 10)).items.toSet,
      LoadFixture.supportRows(edge).toSet
    )
    // graph.relations.affiliated-with.v1 / graph.relations.has-topic.v1 / graph.edge-evidence.v1
    val affiliated = right(graph.relations(researcherRef, EdgeClass.AFFILIATED_WITH, 5)).items
    assertEquals(affiliated, data.affiliated)
    assertEquals(
      affiliated.map(_.properties("label")),
      Vector(HostileEdgeLabel),
      "a ';' in an edge String survives the load"
    )
    assertEquals(
      right(graph.relations(Samples.ref(work.value), EdgeClass.HAS_TOPIC, 5)).items,
      data.hasTopic
    )
    assertEquals(
      right(graph.edgeEvidence(data.affiliated.map(_.edgeId), 10)).items.toSet,
      data.affiliatedEvidence.toSet
    )
    // graph.works-published-in.v1
    val venue = data.venues.head.venueId
    assertEquals(
      right(graph.worksPublishedIn(venue, 20)).items.toSet,
      data.works.filter(_.venueId.contains(venue)).toSet
    )
    // graph.path-frontier.v1 (and the checked re-read of every edge of the found path)
    val path = right(graph.shortestPath(r(0), r(2), 3, Samples.early)).get
    assertEquals((path.researcherIds.head, path.researcherIds.last, path.hops), (r(0), r(2), 2))
    assertEquals(right(graph.shortestPath(r(0), r(7), 3, Samples.early)), None)
